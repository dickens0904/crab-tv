package com.fongmi.android.tv.offline;

import com.fongmi.android.tv.App;
import android.util.Log;

import com.fongmi.android.tv.api.SiteApi;
import com.fongmi.android.tv.bean.Episode;
import com.fongmi.android.tv.bean.Flag;
import com.fongmi.android.tv.bean.OfflineCache;
import com.fongmi.android.tv.bean.Result;
import com.fongmi.android.tv.db.OfflineDatabase;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.Init;
import com.github.catvod.utils.Path;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 手机版离线缓存的索引与串行下载队列（2026-11-13）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>内存索引 {@link #map} 与 Room 表双向同步，UI（选集网格每个 item）查询是 O(1)，
 *       不会在 bindViewHolder 里打 SQLite。</li>
 *   <li><b>单线程串行</b>：批量缓存几十集时不会并发把网络打满，也避免 wmdb 那类限流问题。</li>
 *   <li>下载产物通过 9978 本地 /file/ 服务重放，播放链路完全不用改。</li>
 * </ul>
 */
public class OfflineCacheManager {

    private static final String TAG = "OfflineCache";

    private static final class Holder {
        private static final OfflineCacheManager INSTANCE = new OfflineCacheManager();
    }

    public static OfflineCacheManager get() {
        return Holder.INSTANCE;
    }

    public interface Listener {
        void onChanged(String key);
    }

    private final ConcurrentHashMap<String, OfflineCache> map = new ConcurrentHashMap<>();
    private final Set<String> canceled = ConcurrentHashMap.newKeySet();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Object lock = new Object();

    private volatile boolean loaded;
    private volatile boolean running;
    private volatile String currentKey;
    /** 同时下载的任务数。原来完全串行，批量缓存时后面的排队太久，播放地址签名早就过期了。 */
    private static final int MAX_PARALLEL = 3;
    /** 排队超过这个时长，下载前重新解析一次播放地址（HLS 直链带签名时效）。 */
    private static final long URL_REFRESH_AFTER_MS = 180_000L;
    private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(MAX_PARALLEL);
    /** 正在跑的任务，pause 时统一取消。 */
    private final Set<OfflineDownloader> active = ConcurrentHashMap.newKeySet();
    /** 已提交到线程池、尚未结束的 key，防止同一任务被重复调度。 */
    private final Set<String> inflight = ConcurrentHashMap.newKeySet();
    /** 应用内更新下载期间暂停缓存队列，避免两条 16 路下载互相抢带宽。 */
    private volatile boolean paused;
    /** 失败自动重排次数（内存态，不落库）。 */
    private final ConcurrentHashMap<String, Integer> retries = new ConcurrentHashMap<>();
    private static final int MAX_AUTO_RETRY = 1;

    private OfflineCacheManager() {
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void notifyChanged(String key) {
        App.post(() -> {
            for (Listener listener : listeners) {
                try {
                    listener.onChanged(key);
                } catch (Exception ignored) {
                }
            }
        });
    }

    private synchronized void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        boolean resume = false;
        for (OfflineCache item : OfflineDatabase.get().getOfflineCacheDao().all()) {
            if (item.getStatus() == OfflineCache.DOWNLOADING) {
                // 上次进程被杀时正在下载，重启后继续排队
                item.setStatus(OfflineCache.QUEUED);
                persist(item);
            }
            if (item.getStatus() == OfflineCache.DONE) {
                File local = new File(item.getLocalPath() == null ? "" : item.getLocalPath());
                if (!local.isFile()) {
                    OfflineDatabase.get().getOfflineCacheDao().delete(item.getKey());
                    Task.execute(() -> Path.clear(dir(item.getKey())));
                    continue;
                }
                // 2026-11-19: 旧版本会把落地页/纯链接当视频标成 DONE，这里纠正历史脏数据
                if (!local.getName().endsWith(".m3u8")) {
                    try {
                        OfflineDownloader.validateContent(local, null, local.getPath());
                    } catch (Exception e) {
                        item.setStatus(OfflineCache.FAILED);
                        item.setError("缓存的不是实际视频，请重新下载");
                        persist(item);
                    }
                }
            }
            if (item.getStatus() == OfflineCache.QUEUED) resume = true;
            map.put(item.getKey(), item);
        }
        // 关键：进程重启后未完成的批量任务必须自动续跑，否则永远停在「排队中」
        if (resume) startQueue();
    }

    private static void persist(OfflineCache item) {
        OfflineDatabase.get().getOfflineCacheDao().insert(item);
    }

    public static boolean isCacheable(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    /**
     * App 启动时调用：载入索引，并自动续跑上次进程被杀时未完成的下载。
     * 必须主动触发——索引是惰性的，否则重启后排队的任务永远等不到启动。
     */
    public void resume() {
        ensureLoaded();
    }

    public OfflineCache find(String episodeUrl) {
        ensureLoaded();
        return map.get(OfflineCache.keyOf(episodeUrl));
    }

    public OfflineCache findByKey(String key) {
        ensureLoaded();
        return map.get(key);
    }

    public List<OfflineCache> all() {
        ensureLoaded();
        List<OfflineCache> result = new ArrayList<>(map.values());
        result.sort(Comparator.comparingLong(OfflineCache::getCreatedAt).reversed());
        return result;
    }

    public static File baseDir() {
        File external = Init.context().getExternalFilesDir(null);
        return new File(external == null ? Path.cache() : external, "offline");
    }

    public static File dir(String key) {
        return new File(baseDir(), key);
    }

    /** 交给 VideoActivity.start(url) 播放的本地地址。 */
    public static String playUrl(OfflineCache item) {
        Server.get().start();
        return Server.get().getAddress("/file/" + item.getLocalPath());
    }

    /**
     * 加入缓存队列。
     *
     * @return true=已入队或已缓存；false=地址不是可直接下载的 http(s)（需源站二次解析）
     */
    public boolean enqueue(String episodeUrl, String episodeName, String vodName, String vodId, String vodPic, String siteKey) {
        if (!isCacheable(episodeUrl)) return false;
        ensureLoaded();
        String key = OfflineCache.keyOf(episodeUrl);
        OfflineCache exist = map.get(key);
        if (exist != null && (exist.isDone() || exist.isActive())) return true;
        OfflineCache item = exist == null
                ? new OfflineCache(episodeUrl, episodeName, vodName, vodId, vodPic, siteKey)
                : exist;
        item.setStatus(OfflineCache.QUEUED);
        item.setProgress(0);
        item.setBytes(0);
        item.setError(null);
        item.setVodName(vodName);
        item.setEpisodeName(episodeName);
        item.setCreatedAt(System.currentTimeMillis());
        map.put(key, item);
        // 用户手动（重新）点缓存：重置自动重试计数，保证还能再自动补一次
        retries.remove(key);
        persist(item);
        notifyChanged(key);
        startQueue();
        return true;
    }

    /** 取消（下载中则中断）并从索引/磁盘删除。 */
    public void delete(String key) {
        ensureLoaded();
        canceled.add(key);
        retries.remove(key);
        map.remove(key);
        OfflineDatabase.get().getOfflineCacheDao().delete(key);
        // 删几百个分片放后台，避免主线程掉帧
        Task.execute(() -> {
            Path.clear(dir(key));
            removeEmptyBase();
        });
        notifyChanged(key);
    }

    private void removeEmptyBase() {
        File base = baseDir();
        String[] children = base.list();
        if (base.isDirectory() && children != null && children.length == 0) base.delete();
    }

    private void startQueue() {
        if (paused) return;
        synchronized (lock) {
            if (running) return;
            running = true;
        }
        Task.execute(this::dispatch);
    }

    /**
     * 派发器：把 QUEUED 的任务提交到固定 3 线程的池子里并行下载。
     * 每个任务结束后会再调一次 startQueue，把排队中的补上。
     */
    private void dispatch() {
        while (!paused) {
            // 2026-12-26: 播放期间只保留 1 个缓存任务，避免后台缓存把播放带宽挤到很低
            int cap = com.fongmi.android.tv.player.PlayerManager.isPlaybackActive() ? 1 : MAX_PARALLEL;
            if (inflight.size() >= cap) break;
            OfflineCache next = nextQueued();
            if (next == null) break;
            String key = next.getKey();
            if (!inflight.add(key)) break;
            next.setStatus(OfflineCache.DOWNLOADING);
            persist(next);
            notifyChanged(key);
            pool.execute(() -> {
                try {
                    download(next);
                } finally {
                    inflight.remove(key);
                    startQueue();
                }
            });
        }
        synchronized (lock) {
            running = false;
        }
    }

    /** 应用内更新开始时调用：暂停排队并中断当前这一集（退回队列，不算失败）。 */
    public void pauseForUpdate() {
        paused = true;
        for (OfflineDownloader downloader : active) {
            try {
                downloader.cancel();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 应用内更新结束（成功/失败/取消）后调用，恢复缓存队列。 */
    public void resumeAfterUpdate() {
        if (!paused) return;
        paused = false;
        startQueue();
    }

    /**
     * 重新解析播放地址：站点详情 -> 同名分集 -> 播放接口。
     * 只在排队超过 {@link #URL_REFRESH_AFTER_MS} 时调用，避免正常下载多做一次网络请求。
     */
    private String refreshPlayUrl(OfflineCache item) {
        long waited = System.currentTimeMillis() - item.getCreatedAt();
        if (waited < URL_REFRESH_AFTER_MS) return null;
        String siteKey = item.getSiteKey();
        String vodId = item.getVodId();
        String epName = item.getEpisodeName();
        if (siteKey == null || vodId == null || epName == null) return null;
        try {
            Result detail = SiteApi.detailContent(siteKey, vodId);
            if (detail == null || detail.getList().isEmpty()) return null;
            for (Flag flag : detail.getList().get(0).getFlags()) {
                for (Episode ep : flag.getEpisodes()) {
                    if (!epName.equals(ep.getName())) continue;
                    Result play = SiteApi.playerContent(siteKey, flag.getFlag(), ep.getUrl());
                    String fresh = play == null || play.getUrl() == null ? "" : play.getUrl().v();
                    if (!fresh.isEmpty()) {
                        item.setEpisodeUrl(fresh);
                        persist(item);
                        Log.i(TAG, "refreshed play url for " + item.getVodName() + " / " + epName);
                        return fresh;
                    }
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "refresh play url failed: " + e);
        }
        return null;
    }

    private OfflineCache nextQueued() {
        OfflineCache best = null;
        for (OfflineCache item : map.values()) {
            if (item.getStatus() != OfflineCache.QUEUED) continue;
            if (best == null || item.getCreatedAt() < best.getCreatedAt()) best = item;
        }
        return best;
    }

    private void download(OfflineCache item) {
        String key = item.getKey();
        // 任务可能在排队期间被用户删掉，别把它重新写回库
        if (!map.containsKey(key) || canceled.contains(key)) return;
        canceled.remove(key);
        currentKey = key;
        item.setStatus(OfflineCache.DOWNLOADING);
        item.setProgress(0);
        item.setError(null);
        persist(item);
        notifyChanged(key);
        OfflineDownloader downloader = new OfflineDownloader();
        active.add(downloader);
        // 排队久了入队的播放地址（HLS 签名）已经过期，先重新解析一次，失败才退回原地址
        String playUrl = refreshPlayUrl(item);
        if (playUrl == null || playUrl.isEmpty()) playUrl = item.getEpisodeUrl();
        int[] last = {-1};
        try {
            File file = downloader.run(playUrl, dir(key), (percent, bytes) -> {
                if (canceled.contains(key)) return;
                boolean changed = percent == 0 || percent == 100 || percent - last[0] >= 2;
                if (!changed) return;
                last[0] = percent;
                item.setProgress(percent);
                item.setBytes(bytes);
                persist(item);
                notifyChanged(key);
            }, () -> canceled.contains(key));
            if (!canceled.contains(key)) {
                item.setLocalPath(file.getAbsolutePath());
                item.setStatus(OfflineCache.DONE);
                item.setProgress(100);
                persist(item);
                retries.remove(key);
            }
        } catch (Exception e) {
            if (paused) {
                // 被更新下载抢占：退回队列，更新结束后接着下（已落盘的分片会跳过）
                item.setStatus(OfflineCache.QUEUED);
                persist(item);
            } else if (!canceled.contains(key)) {
                // 网络抖动/单片多次重试失败很常见，自动重排一次；再失败才标 FAILED 让用户手动重试
                int tried = retries.merge(key, 1, Integer::sum);
                if (tried <= MAX_AUTO_RETRY) {
                    item.setStatus(OfflineCache.QUEUED);
                    item.setError(null);
                    persist(item);
                } else {
                    item.setStatus(OfflineCache.FAILED);
                    item.setError(e.getMessage() == null ? "download failed" : e.getMessage());
                    persist(item);
                }
            }
        } finally {
            active.remove(downloader);
            currentKey = null;
            notifyChanged(key);
        }
    }
}

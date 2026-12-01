package top.jessi.okgo.host;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

import top.jessi.okgo.utils.ILog;

/**
 * 主机地址管理
 * <p>
 * 管理默认主机地址（兜底）与故障转移主机池。
 * 主机池有序去重，请求失败时会依次移除并切换下一个，池空后走默认地址。
 * <p>
 * 通过 {@link #addHosts(Collection)} 追加配置：首次调用的时候集合的最后一个元素将作为默认地址（兜底），
 * 其余元素作为故障转移池；后续调用的新元素会插入到故障转移池的头部，默认地址保持不变。
 */
public class HostManager {

    private static volatile HostManager sInstance;

    /** 默认主机地址（兜底，永不移除） */
    @Nullable
    private String mDefaultHost;
    /** 故障转移主机池（有序、去重） */
    private final LinkedHashSet<String> mHostSet = new LinkedHashSet<>();
    /** 线程安全锁 */
    private final Object mLock = new Object();

    private HostManager() {
    }

    public static HostManager getInstance() {
        if (sInstance == null) {
            synchronized (HostManager.class) {
                if (sInstance == null) {
                    sInstance = new HostManager();
                }
            }
        }
        return sInstance;
    }

    /**
     * 是否已配置主机地址（至少调用过一次 {@link #addHosts(Collection)}）
     */
    public boolean isConfigured() {
        synchronized (mLock) {
            return mDefaultHost != null;
        }
    }

    /**
     * 添加主机地址（每次调用都是追加，首次调用同样适用）。
     * <p>
     * 首次调用：集合的最后一个元素作为默认地址（兜底，永不移除），其余元素作为故障转移池。
     * 例如：addHosts([A, B, C]) => 默认地址 = C，故障转移池 = [A, B]。
     * <p>
     * 后续调用：新元素插入到故障转移池的头部（优先使用），默认地址保持不变。
     * 例如：再次 addHosts([D, E]) => 故障转移池 = [D, E, A, B]，默认地址仍为 C。
     *
     * @param hosts 主机地址集合，不能为空且不能包含 null 元素
     */
    public void addHosts(Collection<String> hosts) {
        List<String> list = validateHosts(hosts);
        synchronized (mLock) {
            if (mDefaultHost == null) {
                // 首次添加：最后一个作为默认地址（兜底），其余作为故障转移池
                mDefaultHost = list.get(list.size() - 1);
                if (list.size() > 1) {
                    mHostSet.addAll(list.subList(0, list.size() - 1));
                }
            } else {
                // 后续添加：新元素插入到故障转移池的头部，默认地址保持不变
                LinkedHashSet<String> newSet = new LinkedHashSet<>();
                newSet.addAll(list);
                newSet.addAll(mHostSet);
                mHostSet.clear();
                mHostSet.addAll(newSet);
            }
        }
        ILog.d("HostManager addHosts", "default=" + mDefaultHost + ", pool=" + mHostSet);
    }

    /**
     * 恢复主机地址池（清空池和默认地址后，重新调用 {@link #addHosts(Collection)}）
     */
    public void reset(Collection<String> hosts) {
        // 先校验，校验通过后再清空，避免非法入参导致配置丢失
        validateHosts(hosts);
        synchronized (mLock) {
            mDefaultHost = null;
            mHostSet.clear();
        }
        addHosts(hosts);
    }

    /**
     * 校验主机地址集合，返回列表形式
     */
    private List<String> validateHosts(Collection<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            throw new IllegalArgumentException("hosts must not be null or empty");
        }
        List<String> list = new ArrayList<>(hosts);
        for (String host : list) {
            if (host == null) {
                throw new IllegalArgumentException("hosts must not contain null");
            }
        }
        return list;
    }

    /**
     * 获取当前可用的主机地址。
     * <p>
     * 优先返回故障转移池的第一个；池为空时返回默认地址（兜底）；
     * 未配置时返回 null。
     */
    @Nullable
    public String getHost() {
        synchronized (mLock) {
            if (!mHostSet.isEmpty()) {
                return mHostSet.iterator().next();
            }
            return mDefaultHost;
        }
    }

    /**
     * 移除一个失败的主机地址（只操作故障转移池，默认地址不受影响）
     */
    public void removeHost(String host) {
        if (host == null) {
            return;
        }
        synchronized (mLock) {
            mHostSet.remove(host);
            ILog.d("HostManager removeHost", "remove=" + host + ", remain=" + mHostSet);
        }
    }

    /**
     * 故障转移池是否还有可用地址
     */
    public boolean hasNext() {
        synchronized (mLock) {
            return !mHostSet.isEmpty();
        }
    }

    /**
     * 获取默认主机地址（兜底）
     */
    @Nullable
    public String getDefaultHost() {
        synchronized (mLock) {
            return mDefaultHost;
        }
    }

    /**
     * 获取当前所有主机地址列表（故障转移池 + 默认地址）。
     * <p>
     * 顺序为：池中的地址（新 → 旧）在前，默认地址在最后。
     * 例如：池 [A, B]，默认 C，则返回 [A, B, C]。未配置时返回空列表。
     */
    @NonNull
    public List<String> getHosts() {
        synchronized (mLock) {
            List<String> list = new ArrayList<>(mHostSet);
            if (mDefaultHost != null) {
                list.add(mDefaultHost);
            }
            return list;
        }
    }
}

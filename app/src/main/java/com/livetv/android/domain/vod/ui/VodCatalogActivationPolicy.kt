package com.livetv.android.domain.vod.ui

/**
 * L1 分类激活的幂等决策（纯 Kotlin，零 Android 依赖）。
 *
 * 同一分类的任何激活入口（首次 attach、ViewPager 选中、重复点击当前分类）都必须先经过本决策：
 * - 已有在途请求：不重复启动，也不释放既有请求的占用；
 * - 内存快照仍新鲜（已含第 1 页且未过期）：直接复用，不再加载；
 * - 从未加载或缓存已过期：按既有 SWR 策略走快照 + 刷新。
 */
object VodCatalogActivationPolicy {

    enum class Action { NO_OP_IN_FLIGHT, USE_MEMORY, LOAD, NO_OP_INACTIVE }

    fun decide(inFlight: Boolean, memoryFresh: Boolean): Action = when {
        inFlight -> Action.NO_OP_IN_FLIGHT
        memoryFresh -> Action.USE_MEMORY
        else -> Action.LOAD
    }

    /**
     * 生命周期恢复 / 宿主切回可见时的决策：面板不可见时直接短路，避免在后台页发起无意义加载；
     * 可见时完全复用 [decide] 的请求占用与缓存新鲜度判定。
     */
    fun decideResume(panelActive: Boolean, inFlight: Boolean, memoryFresh: Boolean): Action =
        if (!panelActive) Action.NO_OP_INACTIVE else decide(inFlight, memoryFresh)
}

/**
 * 单分类分页请求身份状态（纯 Kotlin，零 Android 依赖）。
 *
 * 每个请求持有唯一 token，只有当前 token 的持有者可以归还身份；旧请求结束时不会清掉
 * 新请求的身份，配合协调器的在途占用校验杜绝提前释放与误释放。
 */
class VodCatalogPageRequestState {

    private var sequence: Long = 0L
    private var activeToken: Long = 0L

    val inFlight: Boolean
        get() = activeToken != 0L

    /** 空闲时分配新 token；已有在途请求时返回 null，确保不重复启动。 */
    fun tryStart(): Long? {
        if (activeToken != 0L) return null
        sequence += 1L
        activeToken = sequence
        return activeToken
    }

    /** 新世代请求（如手动刷新）接管在途槽位；旧 token 随即失效。 */
    fun beginNew(): Long {
        sequence += 1L
        activeToken = sequence
        return activeToken
    }

    fun isCurrent(token: Long): Boolean = token != 0L && token == activeToken

    /** 仅当前 token 的持有者可以归还身份；返回是否真正归还。 */
    fun finish(token: Long): Boolean {
        if (!isCurrent(token)) return false
        activeToken = 0L
        return true
    }
}

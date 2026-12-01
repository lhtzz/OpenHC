package io.github.gcbond.openhc.platform.media

/** 解码器锁下调用。新画布接管后，旧页面迟到的销毁/退后台不能解绑新画布。 */
internal class SurfaceOutputOwnership {
    private var owner: Any? = null

    fun accepts(candidate: Any, hasSurface: Boolean): Boolean {
        if (hasSurface) {
            owner = candidate
            return true
        }
        if (owner !== candidate) return false
        owner = null
        return true
    }
}

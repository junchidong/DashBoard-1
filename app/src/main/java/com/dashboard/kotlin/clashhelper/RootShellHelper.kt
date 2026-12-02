package com.dashboard.kotlin.clashhelper

import android.util.Log
import com.topjohnwu.superuser.Shell
import java.util.concurrent.TimeUnit

object RootShellHelper {
    private const val TAG = "RootShellHelper"
    private const val SHELL_TIMEOUT_SEC = 10L
    private const val PROBE_TIMEOUT_MS = 4000L

    private val shellLock = Any()

    /**
     * 统一构建参数：
     * - FLAG_MOUNT_MASTER：在 Magisk / KernelSU / APatch 下使用全局挂载命名空间，
     *   避免应用位于排除列表或 Zygisk Next 执行仅还原挂载时继承被卸载的命名空间。
     * - 10 秒超时：防止 Android 10-17 或 Root 管理器状态切换瞬间阻塞管道。
     */
    fun createBuilder(): Shell.Builder =
        Shell.Builder.create()
            .setFlags(Shell.FLAG_MOUNT_MASTER)
            .setInitializers(Shell.Initializer::class.java)
            .setTimeout(SHELL_TIMEOUT_SEC)

    /**
     * 构建独立的控制面 Root Shell（供 ClashStatus.opsShell 使用）。
     */
    fun buildDedicatedShell(): Shell = createBuilder().build()

    /**
     * 检测并原地自愈全局主 Root Shell：
     * 1. 若已有存活的 Root 缓存 Shell，按需做轻量活体检查后直接复用。
     * 2. 若缓存 Shell 已断开或降级为非 Root Shell，立即 close 销毁，防止 libsu 永久缓存非 Root 会话。
     * 3. 尝试重建主 Shell；若仍非 Root 则立即清理缓存，绝不污染后续调用。
     */
    fun ensureRootShell(forceVerify: Boolean = false): Boolean = synchronized(shellLock) {
        val cached = Shell.getCachedShell()
        if (cached != null && cached.isAlive && cached.isRoot) {
            if (!forceVerify) return@synchronized true
            val aliveOk = runCatching {
                cached.newJob().add("true").exec().isSuccess
            }.getOrDefault(false)
            if (aliveOk && cached.isAlive && cached.isRoot) {
                return@synchronized true
            }
            Log.w(TAG, "Cached root shell failed liveness check, rebuilding")
            runCatching { cached.close() }
        } else if (cached != null) {
            Log.w(TAG, "Closing stale/non-root cached shell (alive=${cached.isAlive}, root=${cached.isRoot})")
            runCatching { cached.close() }
        }

        val rebuilt = runCatching { Shell.getShell() }.getOrNull()
        if (rebuilt != null && rebuilt.isAlive && rebuilt.isRoot) {
            return@synchronized true
        }
        if (rebuilt != null) {
            runCatching { rebuilt.close() }
        }

        if (probeSuBinary()) {
            val retryShell = runCatching { Shell.getShell() }.getOrNull()
            if (retryShell != null && retryShell.isAlive && retryShell.isRoot) {
                return@synchronized true
            }
            if (retryShell != null) {
                runCatching { retryShell.close() }
            }
        }
        false
    }

    private fun probeSuBinary(): Boolean {
        val candidates = arrayOf(
            arrayOf("su", "--mount-master", "-c", "exit 0"),
            arrayOf("su", "-c", "exit 0")
        )
        for (cmd in candidates) {
            var proc: Process? = null
            try {
                proc = ProcessBuilder(*cmd)
                    .redirectErrorStream(true)
                    .start()
                val finished = proc.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                if (finished && proc.exitValue() == 0) {
                    return true
                }
                if (!finished) {
                    proc.destroyForcibly()
                }
            } catch (_: Throwable) {
                runCatching { proc?.destroyForcibly() }
            }
        }
        return false
    }
}
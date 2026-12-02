package com.dashboard.kotlin

import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.dashboard.kotlin.clashhelper.ClashStatus
import com.dashboard.kotlin.clashhelper.RootShellHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class TileButtonService : TileService() {
    companion object {
        const val TAG = "TileButtonService"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var statusJob: Job? = null
    private var clickJob: Job? = null

    override fun onTileAdded() {
        qsTile?.let { tile ->
            tile.label = getString(R.string.app_name)
            tile.updateTile()
        }
        serviceScope.launch {
            val hasSu = RootShellHelper.ensureRootShell(forceVerify = true)
            val status = if (hasSu) {
                ClashStatus.resetOpsShellIfInvalid()
                ClashStatus.getRunStatus()
            } else {
                null
            }
            withContext(Dispatchers.Main) {
                qsTile?.let { tile ->
                    if (!hasSu || status == null) {
                        applyNoRoot(tile)
                    } else {
                        applyStatus(tile, status)
                    }
                }
            }
        }
    }

    override fun onStartListening() {
        Log.d(TAG, "onStartListening: ")
        qsTile?.let { tile ->
            tile.label = getString(R.string.app_name)
            tile.updateTile()
        }
        statusJob?.cancel()
        statusJob = serviceScope.launch {
            var lastStatus: ClashStatus.Status? = null
            var lastNoRoot = false
            var needForceVerify = !ClashStatus.isCmdRunning

            while (isActive) {
                val hasSu = RootShellHelper.ensureRootShell(forceVerify = needForceVerify)
                needForceVerify = false

                if (!hasSu) {
                    if (!lastNoRoot) {
                        lastNoRoot = true
                        lastStatus = null
                        withContext(Dispatchers.Main) {
                            qsTile?.let { tile -> applyNoRoot(tile) }
                        }
                    }
                    delay(1500L)
                    needForceVerify = true
                    continue
                }

                if (lastNoRoot) {
                    lastNoRoot = false
                    ClashStatus.onRootRestored()
                }

                val seenEpoch = ClashStatus.statusEpoch
                val status = ClashStatus.getRunStatus()
                if (status != lastStatus) {
                    lastStatus = status
                    withContext(Dispatchers.Main) {
                        qsTile?.let { tile -> applyStatus(tile, status) }
                    }
                }
                val waitMs = if (status == ClashStatus.Status.CmdRunning || ClashStatus.isCmdRunning) 150L else 500L
                withTimeoutOrNull(waitMs) {
                    ClashStatus.statusSignal.first { it != seenEpoch }
                }
            }
        }
    }

    override fun onStopListening() {
        Log.d(TAG, "onStopListening: ")
        statusJob?.cancel()
        statusJob = null
        qsTile?.let { tile ->
            tile.label = getString(R.string.app_name)
            tile.updateTile()
        }
    }

    override fun onClick() {
        Log.d(TAG, "onClick: ")
        if (clickJob?.isActive == true) return
        qsTile?.let { tile ->
            tile.label = getString(R.string.app_name)
            tile.state = Tile.STATE_UNAVAILABLE
            tile.icon = Icon.createWithResource(applicationContext, R.drawable.ic_refresh)
            tile.updateTile()
        }
        clickJob = serviceScope.launch {
            val hasSu = RootShellHelper.ensureRootShell(forceVerify = true)
            if (!hasSu) {
                withContext(Dispatchers.Main) {
                    qsTile?.let { tile -> applyNoRoot(tile) }
                }
                return@launch
            }
            ClashStatus.resetOpsShellIfInvalid()

            runCatching {
                when (ClashStatus.getRunStatus()) {
                    ClashStatus.Status.CmdRunning -> Unit
                    ClashStatus.Status.Running -> ClashStatus.stop()
                    ClashStatus.Status.Stop -> ClashStatus.start()
                }
                delay(80)
                var waitCount = 0
                while (isActive && waitCount < 240) {
                    val seenEpoch = ClashStatus.statusEpoch
                    if (ClashStatus.getRunStatus() != ClashStatus.Status.CmdRunning) break
                    withTimeoutOrNull(150L) {
                        ClashStatus.statusSignal.first { it != seenEpoch }
                    }
                    waitCount++
                }
            }
            val finalStatus = ClashStatus.getRunStatus()
            withContext(Dispatchers.Main) {
                qsTile?.let { tile -> applyStatus(tile, finalStatus) }
            }
        }
    }

    override fun onDestroy() {
        statusJob?.cancel()
        clickJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun applyNoRoot(tile: Tile) {
        tile.label = getString(R.string.app_name)
        tile.state = Tile.STATE_UNAVAILABLE
        tile.icon = Icon.createWithResource(
            applicationContext,
            R.drawable.ic_service_not_running
        )
        tile.updateTile()
    }

    private fun applyStatus(tile: Tile, status: ClashStatus.Status) {
        tile.label = getString(R.string.app_name)
        when (status) {
            ClashStatus.Status.CmdRunning -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.icon = Icon.createWithResource(applicationContext, R.drawable.ic_refresh)
            }
            ClashStatus.Status.Running -> {
                tile.state = Tile.STATE_ACTIVE
                tile.icon = Icon.createWithResource(applicationContext, R.drawable.ic_activited)
            }
            ClashStatus.Status.Stop -> {
                tile.state = Tile.STATE_INACTIVE
                tile.icon = Icon.createWithResource(
                    applicationContext,
                    R.drawable.ic_service_not_running
                )
            }
        }
        tile.updateTile()
    }
}
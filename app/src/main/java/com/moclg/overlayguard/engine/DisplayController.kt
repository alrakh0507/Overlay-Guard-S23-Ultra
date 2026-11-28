/*
 * Copyright 2026 Luka Gejak (luka.gejak@linux.dev)
 *
 * This file is part of Overlay Guard.
 *
 * Modified for Galaxy S23 Ultra brightness compatibility.
 *
 * Overlay Guard is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Overlay Guard is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */

package com.moclg.overlayguard.engine

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import com.moclg.overlayguard.core.BlackoutType
import com.moclg.overlayguard.core.DisplayPowerMode
import com.moclg.overlayguard.core.ExecutionResult
import com.moclg.overlayguard.core.IExecutionHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class DisplayController(
    private val context: Context,
    private val executionHandler: IExecutionHandler,
    private var blackoutType: BlackoutType
) {

    private val resolver = context.contentResolver

    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val displayMutex = Mutex()

    private var state: DisplayState = DisplayState.CLEAR

    private var savedBrightness: SavedBrightness? = null

    private var blankWakeLock: PowerManager.WakeLock? = null

    suspend fun updateBlackoutType(type: BlackoutType) {
        displayMutex.withLock {
            if (blackoutType == type) return

            if (state == DisplayState.BLANKED) {
                restoreLocked()
            }

            if (state == DisplayState.BLANKED) return

            blackoutType = type
        }
    }

    suspend fun blank() {
        displayMutex.withLock {

            if (state == DisplayState.BLANKED) {
                refreshBlankWakeLock()
                return
            }

            acquireBlankWakeLock()

            try {
                val result = when (blackoutType) {
                    BlackoutType.ABSOLUTE_DIM ->
                        forceSurfaceBrightnessOff()

                    BlackoutType.TRUE_EXTINGUISH ->
                        forceSurfacePowerOff()
                }

                if (result.success) {
                    state = DisplayState.BLANKED

                    Log.i(
                        TAG,
                        "Display blanked using $blackoutType"
                    )
                } else {
                    state = DisplayState.BLANKED

                    Log.w(
                        TAG,
                        "Display blank failed: ${result.output}"
                    )

                    restoreLocked()
                    releaseBlankWakeLock()
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state = DisplayState.BLANKED

                Log.e(TAG, "Display blank error", e)

                restoreLocked()
                releaseBlankWakeLock()
            }
        }
    }

    suspend fun restore() {
        displayMutex.withLock {
            restoreLocked()
        }
    }

    suspend fun close() {
        displayMutex.withLock {
            try {
                restoreLocked()
            } finally {
                releaseBlankWakeLock()
            }
        }
    }

    private suspend fun restoreLocked() {

        if (state == DisplayState.CLEAR &&
            savedBrightness == null
        ) return

        try {

            val result = when (blackoutType) {
                BlackoutType.ABSOLUTE_DIM ->
                    restoreBrightness()

                BlackoutType.TRUE_EXTINGUISH ->
                    restoreFromSurfacePowerOff()
            }

            if (result.success) {

                state = DisplayState.CLEAR

                releaseBlankWakeLock()

                Log.i(
                    TAG,
                    "Display restored from $blackoutType"
                )

            } else {

                Log.w(
                    TAG,
                    "Display restore failed: ${result.output}"
                )
            }

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Display restoration error", e)
        }
    }

    private suspend fun forceAbsoluteDim(): ExecutionResult {

        return withContext(Dispatchers.IO) {

            if (savedBrightness == null) {
                savedBrightness = readBrightness()
            }

            executionHandler.executeShellCommand(
                "settings put system screen_brightness_mode 0 && " +
                    "settings put system screen_brightness 0"
            )
        }
    }

    private suspend fun forceSurfaceBrightnessOff(): ExecutionResult {

        return withContext(Dispatchers.IO) {

            if (savedBrightness == null) {
                savedBrightness = readBrightness()
            }

            val manualModeResult =
                executionHandler.executeShellCommand(
                    "settings put system screen_brightness_mode 0"
                )

            if (!manualModeResult.success) {

                Log.w(
                    TAG,
                    "Unable to force manual brightness mode"
                )
            }

            val result = setSurfaceBrightnessWithRetry(
                SURFACE_BRIGHTNESS_OFF
            )

            if (result.success) {

                result

            } else {

                Log.w(
                    TAG,
                    "Surface brightness off failed; using fallback"
                )

                forceAbsoluteDim()
            }
        }
    }

    private suspend fun forceSurfacePowerOff(): ExecutionResult {

        return withContext(Dispatchers.IO) {

            if (savedBrightness == null) {
                savedBrightness = readBrightness()
            }

            val manualModeResult =
                executionHandler.executeShellCommand(
                    "settings put system screen_brightness_mode 0"
                )

            if (!manualModeResult.success) {
                Log.w(TAG, "Manual brightness mode failed")
            }

            val brightnessResult =
                setSurfaceBrightnessWithRetry(
                    SURFACE_BRIGHTNESS_OFF
                )

            if (!brightnessResult.success) {

                Log.w(
                    TAG,
                    "Pre-black surface brightness failed"
                )
            }

            val powerResult =
                setDisplayPowerModeWithRetry(
                    DisplayPowerMode.OFF
                )

            if (powerResult.success) {

                powerResult

            } else {

                Log.w(
                    TAG,
                    "Surface power-off failed"
                )

                restoreBrightness()

                powerResult
            }
        }
    }

    private suspend fun restoreFromSurfacePowerOff(): ExecutionResult {

        return withContext(Dispatchers.IO) {

            val powerResult =
                setDisplayPowerModeWithRetry(
                    DisplayPowerMode.NORMAL
                )

            val brightnessResult = restoreBrightness()

            if (!brightnessResult.success) {

                Log.w(
                    TAG,
                    "Brightness restore after power-on failed"
                )
            }

            if (!powerResult.success) {
                powerResult
            } else {
                brightnessResult
            }
        }
    }

    private suspend fun restoreBrightness(): ExecutionResult {

        return withContext(Dispatchers.IO) {

            val original = savedBrightness

            val mode = original?.mode
                ?: Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC

            val brightness = (
                original?.brightness
                    ?: DEFAULT_RESTORE_BRIGHTNESS
                ).coerceIn(1, 255)

            try {

                val surfaceResult =
                    setSurfaceBrightnessWithRetry(
                        brightness / 255.0f
                    )

                if (!surfaceResult.success) {

                    Log.w(
                        TAG,
                        "Surface brightness restore failed: " +
                            surfaceResult.output
                    )
                }

                val result =
                    executionHandler.executeShellCommand(
                        "settings put system screen_brightness " +
                            "$brightness && " +
                            "settings put system " +
                            "screen_brightness_mode $mode"
                    )

                if (result.success &&
                    surfaceResult.success
                ) {

                    savedBrightness = null

                    ExecutionResult.ok(
                        "Brightness restored successfully"
                    )

                } else if (!result.success) {

                    result

                } else {

                    surfaceResult
                }

            } catch (e: CancellationException) {

                throw e

            } catch (e: Exception) {

                Log.e(
                    TAG,
                    "Brightness restore exception",
                    e
                )

                ExecutionResult.failure(
                    e.message ?: "Brightness restore failed"
                )
            }
        }
    }

    private suspend fun setSurfaceBrightnessWithRetry(
        brightness: Float
    ): ExecutionResult {

        var lastResult = ExecutionResult.failure(
            "Surface brightness command not attempted"
        )

        repeat(SURFACE_COMMAND_ATTEMPTS) { attempt ->

            if (attempt > 0) {
                delay(SURFACE_COMMAND_RETRY_DELAY_MS)
            }

            val result =
                executionHandler.setSurfaceBrightness(
                    brightness
                )

            if (result.success) {
                return result
            }

            lastResult = result
        }

        return lastResult
    }

    private suspend fun setDisplayPowerModeWithRetry(
        mode: DisplayPowerMode
    ): ExecutionResult {

        var lastResult = ExecutionResult.failure(
            "Display power command not attempted"
        )

        repeat(SURFACE_COMMAND_ATTEMPTS) { attempt ->

            if (attempt > 0) {
                delay(SURFACE_COMMAND_RETRY_DELAY_MS)
            }

            val result =
                executionHandler.setDisplayPowerMode(
                    mode
                )

            if (result.success) {
                return result
            }

            lastResult = result
        }

        return lastResult
    }

    private fun acquireBlankWakeLock() {

        val lock = blankWakeLock
            ?: powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                WAKE_LOCK_TAG
            ).apply {

                setReferenceCounted(false)

                blankWakeLock = this
            }

        if (!lock.isHeld) {
            lock.acquire(BLANK_WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun refreshBlankWakeLock() {

        val lock = blankWakeLock

        if (lock == null || !lock.isHeld) {

            acquireBlankWakeLock()

        } else {

            lock.acquire(BLANK_WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseBlankWakeLock() {

        val lock = blankWakeLock ?: return

        if (lock.isHeld) {

            runCatching {
                lock.release()
            }
        }
    }

    private fun readBrightness(): SavedBrightness {

        val brightness = runCatching {

            Settings.System.getInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS
            )

        }.getOrNull()

        val mode = runCatching {

            Settings.System.getInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE
            )

        }.getOrNull()

        return SavedBrightness(
            brightness = brightness,
            mode = mode
        )
    }

    private enum class DisplayState {
        CLEAR,
        BLANKED
    }

    private data class SavedBrightness(
        val brightness: Int?,
        val mode: Int?
    )

    companion object {

        private const val TAG =
            "DisplayController"

        private const val DEFAULT_RESTORE_BRIGHTNESS =
            128

        private const val SURFACE_BRIGHTNESS_OFF =
            -1.0f

        private const val SURFACE_COMMAND_ATTEMPTS =
            3

        private const val SURFACE_COMMAND_RETRY_DELAY_MS =
            100L

        private const val BLANK_WAKE_LOCK_TIMEOUT_MS =
            10 * 60 * 1000L

        private const val WAKE_LOCK_TAG =
            "OverlayGuard:DisplayBlank"
    }
}


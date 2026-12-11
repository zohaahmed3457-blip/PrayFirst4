package com.prayfirst.android

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import java.time.LocalDate
import java.time.ZoneId

class PrayFirstScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val action = intent?.action ?: return
            val allowedActions = setOf(
                Intent.ACTION_BOOT_COMPLETED,
                "android.intent.action.QUICKBOOT_POWERON",
                "com.htc.intent.action.QUICKBOOT_POWERON",
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_DATE_CHANGED,
                Intent.ACTION_MY_PACKAGE_REPLACED,
                ACTION_WINDOW_TRANSITION,
                ACTION_MIDNIGHT_ROLLOVER,
                ACTION_FOCUS_EXPIRED
            )
            if (!allowedActions.contains(action)) return

            val appContext = context.applicationContext
            val store = PrayFirstScheduleStore(appContext)
            val previousHeartbeatMs = store.getLastHeartbeat()
            val controller = PrayFirstProtectionRuntime.ensureControllerLoaded(appContext)
            val permissions = PrayFirstPermissionManager(appContext, store)

            if (action == Intent.ACTION_TIME_CHANGED || action == Intent.ACTION_TIMEZONE_CHANGED) {
                store.setTimeJumpFlag(true)
            }

            val realNowMs = System.currentTimeMillis()
            val elapsedNowMs = SystemClock.elapsedRealtime()
            val bootCount = PrayFirstProtectionRuntime.currentBootCount(appContext)
            val effectiveNowMs = PrayFirstProtectionRuntime.effectiveNowMs(realNowMs)

            // Reconcile Focus Mode state independently of Salah Lock
            val expectedSessionId = if (action == ACTION_FOCUS_EXPIRED) {
                intent.getStringExtra(EXTRA_FOCUS_SESSION_ID)?.trim()
            } else {
                null
            }
            val loadedFocus = controller.getActiveFocusSession(realNowMs, elapsedNowMs, bootCount)
                ?: store.loadFocusSession()
            if (loadedFocus != null) {
                if (controller.getActiveFocusSession(realNowMs, elapsedNowMs, bootCount) == null) {
                    val restoreEvent = controller.restoreFocusSession(loadedFocus, realNowMs, elapsedNowMs, bootCount)
                    if (restoreEvent != null) {
                        store.saveFocusSession(null)
                        cancelFocusExpirationAlarm(appContext)
                        PrayFirstProtectionRuntime.emitNativeFocusEvent(appContext, restoreEvent)
                    }
                }
                val expiredEvent = controller.reconcileFocusExpiration(
                    wallNowMs = realNowMs,
                    elapsedNowMs = elapsedNowMs,
                    currentBootCount = bootCount,
                    expectedSessionId = expectedSessionId
                )
                if (expiredEvent != null) {
                    store.saveFocusSession(null)
                    cancelFocusExpirationAlarm(appContext)
                    PrayFirstProtectionRuntime.emitNativeFocusEvent(appContext, expiredEvent)
                } else {
                    val currentActive = controller.getActiveFocusSession(realNowMs, elapsedNowMs, bootCount)
                    if (currentActive != null) {
                        store.saveFocusSession(currentActive)
                        scheduleFocusExpirationAlarm(appContext, currentActive, elapsedNowMs)
                    }
                }
            }

            val schedule = controller.getSchedule() ?: store.loadSchedule()
            if (schedule != null) {
                controller.restoreMissedKeys(store.getMissedPrayerKeys())
                if (controller.getPendingLocks().isEmpty()) {
                    controller.restorePendingLocks(store.loadPendingPrayerLocks())
                }
                controller.syncSchedule(
                    schedule,
                    store.getPendingCompletionKeys(),
                    store.getPendingMissedKeys()
                )
                controller.reconcileMissedWindowsSinceLastHeartbeat(previousHeartbeatMs, effectiveNowMs)
                controller.ensurePendingLockForTime(effectiveNowMs)
                store.savePendingPrayerLocks(controller.getPendingLocks())
                rescheduleAlarms(appContext, schedule, effectiveNowMs)
            }

            val needsSalahService = schedule != null &&
                schedule.enabled &&
                schedule.protectedPackages.isNotEmpty()
            val needsFocusService =
                controller.getActiveFocusSession(realNowMs, elapsedNowMs, bootCount) != null

            if ((needsSalahService || needsFocusService) && permissions.hasRequiredBlockingPermissions()) {
                PrayFirstProtectionService.startOrUpdate(appContext)
            } else if (!needsSalahService && !needsFocusService && action == ACTION_FOCUS_EXPIRED) {
                PrayFirstProtectionService.stop(appContext)
            }

            if (action == Intent.ACTION_BOOT_COMPLETED ||
                action == "android.intent.action.QUICKBOOT_POWERON" ||
                action == "com.htc.intent.action.QUICKBOOT_POWERON" ||
                action == Intent.ACTION_MY_PACKAGE_REPLACED ||
                action == ACTION_MIDNIGHT_ROLLOVER
            ) {
                runCatching {
                    PrayFirstProtectionRuntime.reconcileInstalledApps(appContext, notifyWebView = false)
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w("PrayFirstScheduleRx", "Receiver handled exception safely", t)
        }
    }

    companion object {
        const val ACTION_WINDOW_TRANSITION = "com.prayfirst.android.ACTION_WINDOW_TRANSITION"
        const val ACTION_MIDNIGHT_ROLLOVER = "com.prayfirst.android.ACTION_MIDNIGHT_ROLLOVER"
        const val ACTION_FOCUS_EXPIRED = "com.prayfirst.android.ACTION_FOCUS_EXPIRED"
        const val EXTRA_FOCUS_SESSION_ID = "extra_focus_session_id"
        private const val REQUEST_CODE_TRANSITION = 4001
        private const val REQUEST_CODE_MIDNIGHT = 4002
        private const val REQUEST_CODE_FOCUS_EXPIRE = 4003

        fun scheduleFocusExpirationAlarm(
            context: Context,
            session: FocusModeSession,
            elapsedNowMs: Long = SystemClock.elapsedRealtime()
        ) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            cancelFocusExpirationAlarm(context)
            if (!session.active) return

            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else {
                true
            }

            val intent = Intent(context, PrayFirstScheduleReceiver::class.java).apply {
                action = ACTION_FOCUS_EXPIRED
                `package` = context.packageName
                putExtra(EXTRA_FOCUS_SESSION_ID, session.sessionId)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE_FOCUS_EXPIRE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val alarmType: Int
            val triggerAt: Long
            if (session.endElapsedMs != null && session.startElapsedMs != null && elapsedNowMs >= session.startElapsedMs) {
                alarmType = AlarmManager.ELAPSED_REALTIME_WAKEUP
                triggerAt = session.endElapsedMs
            } else {
                alarmType = AlarmManager.RTC_WAKEUP
                triggerAt = session.endWallMs
            }

            try {
                if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(alarmType, triggerAt, pendingIntent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(alarmType, triggerAt, pendingIntent)
                } else {
                    alarmManager.set(alarmType, triggerAt, pendingIntent)
                }
            } catch (_: SecurityException) {
                runCatching {
                    alarmManager.set(alarmType, triggerAt, pendingIntent)
                }
            } catch (_: Exception) {
                // Ignore platform alarm scheduling limits on restricted OEMs
            }
        }

        fun cancelFocusExpirationAlarm(context: Context) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            cancelAlarm(context, alarmManager, ACTION_FOCUS_EXPIRED, REQUEST_CODE_FOCUS_EXPIRE)
        }

        fun rescheduleAlarms(
            context: Context,
            schedule: SynchronizedSchedule,
            nowMs: Long = System.currentTimeMillis()
        ) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            cancelAlarm(context, alarmManager, ACTION_WINDOW_TRANSITION, REQUEST_CODE_TRANSITION)
            cancelAlarm(context, alarmManager, ACTION_MIDNIGHT_ROLLOVER, REQUEST_CODE_MIDNIGHT)

            if (!schedule.enabled || schedule.protectedPackages.isEmpty()) return

            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alarmManager.canScheduleExactAlarms()
            } else {
                true
            }

            val nextTransition = schedule.windows
                .flatMap { listOf(it.startMs, it.endMs) }
                .filter { it > nowMs }
                .minOrNull()

            if (nextTransition != null) {
                scheduleSingleAlarm(
                    context = context,
                    alarmManager = alarmManager,
                    action = ACTION_WINDOW_TRANSITION,
                    requestCode = REQUEST_CODE_TRANSITION,
                    triggerAtMs = nextTransition,
                    exact = canExact
                )
            }

            val zone = try {
                schedule.timezone?.let { ZoneId.of(it) } ?: ZoneId.systemDefault()
            } catch (_: Exception) {
                ZoneId.systemDefault()
            }
            val nextMidnightMs = LocalDate.now(zone).plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            scheduleSingleAlarm(
                context = context,
                alarmManager = alarmManager,
                action = ACTION_MIDNIGHT_ROLLOVER,
                requestCode = REQUEST_CODE_MIDNIGHT,
                triggerAtMs = maxOf(nextMidnightMs, nowMs + 60_000L),
                exact = false
            )
        }

        private fun scheduleSingleAlarm(
            context: Context,
            alarmManager: AlarmManager,
            action: String,
            requestCode: Int,
            triggerAtMs: Long,
            exact: Boolean
        ) {
            val intent = Intent(context, PrayFirstScheduleReceiver::class.java).apply {
                this.action = action
                `package` = context.packageName
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            try {
                if (exact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                } else {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            } catch (_: SecurityException) {
                runCatching {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAtMs, pendingIntent)
                }
            } catch (_: Exception) {
                // Ignore platform alarm scheduling limits on restricted OEMs
            }
        }

        private fun cancelAlarm(
            context: Context,
            alarmManager: AlarmManager,
            action: String,
            requestCode: Int
        ) {
            val intent = Intent(context, PrayFirstScheduleReceiver::class.java).apply {
                this.action = action
                `package` = context.packageName
            }
            val existing = PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (existing != null) {
                alarmManager.cancel(existing)
                existing.cancel()
            }
        }
    }
}

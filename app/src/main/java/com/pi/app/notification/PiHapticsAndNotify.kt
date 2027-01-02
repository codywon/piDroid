package com.pi.app.notification

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.pi.app.R
import com.pi.app.MainActivity
import com.pi.app.data.storage.AppPreferences

class PiHapticsAndNotify(private val context: Context) {
    private val prefs = AppPreferences(context)
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        manager?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    init {
        createNotificationChannel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Pi 任务完成提醒",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "展示 Pi Coding Agent 的任务完成提醒与状态更新"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 120, 80, 180)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    /**
     * 任务完成触觉反馈：清脆双振脉冲
     * 显式附带 NOTIFICATION 级 VibrationAttributes / AudioAttributes，
     * 确保在 MIUI/HyperOS/ColorOS/OneUI 等系统关闭普通触摸震动时依然能正常驱动马达震动。
     */
    fun vibrateTaskCompleted(force: Boolean = false) {
        if (!force && !prefs.hapticsEnabled) return
        val vib = vibrator ?: return
        if (!vib.hasVibrator()) return

        try {
            val timings = longArrayOf(0, 110, 90, 170)
            val amplitudes = intArrayOf(0, 200, 0, 255)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val effect = VibrationEffect.createWaveform(timings, amplitudes, -1)
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_NOTIFICATION)
                    .build()
                vib.vibrate(effect, attrs)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val effect = VibrationEffect.createWaveform(timings, amplitudes, -1)
                @Suppress("DEPRECATION")
                val audioAttrs = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vib.vibrate(effect, audioAttrs)
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(timings, -1)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * 任务完成提示音：对标 pi-web 任务完成 ACK 提示音
     */
    fun playTaskCompletedSound(force: Boolean = false) {
        if (!force && !prefs.completionSoundEnabled) return
        PiSoundSynthesizer.play(context)
    }

    /**
     * 任务完成独立弹出通知（仅在 prefs.taskCompletedNotifyEnabled 开启时发送，避免与常驻通知栏重复堆叠）
     * 明确携带任务会话名称与项目信息，杜绝无名盲盒通知
     */
    fun notifyTaskCompleted(
        sessionTitle: String,
        project: String = "默认项目",
        sessionId: String? = null,
        /** pi-web 0.25.0：本轮以错误结束（`failed`）时标题写成「任务失败」。 */
        failed: Boolean = false,
        /** pi-web 0.27.0：成功结束时服务端附带的回复开头，作为通知摘要。 */
        reply: String? = null
    ) {
        if (!prefs.taskCompletedNotifyEnabled) return
        try {
            val clickIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (!sessionId.isNullOrBlank()) {
                    putExtra("target_session_id", sessionId)
                }
            }
            val requestCode = NOTIFICATION_ID xor (sessionId?.hashCode() ?: 0)
            val pendingIntent = PendingIntent.getActivity(
                context,
                requestCode,
                clickIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_pi)
                .setContentTitle(
                    if (failed) "✗ 任务失败 · $sessionTitle"
                    else "✓ 任务已完成 · $sessionTitle"
                )
                .setContentText(
                    when {
                        failed -> "项目: $project · 本轮以错误结束（点开查看）"
                        !reply.isNullOrBlank() -> "项目: $project · " +
                            reply.trim().replace('\n', ' ').take(120)
                        else -> "项目: $project · 所有步骤已执行完毕"
                    }
                )
                .setContentIntent(pendingIntent)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)

            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {
        }
    }

    /**
     * 更新后台长任务通知（仅在 prefs.taskCompletedNotifyEnabled 开启时发送，默认优先常驻前台服务通知）
     */
    fun updateTaskNotification(title: String, content: String, isFinished: Boolean = false) {
        if (!prefs.taskCompletedNotifyEnabled) return
        try {
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_pi)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .setOngoing(!isFinished)
                .setAutoCancel(isFinished)

            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {
        }
    }

    fun clearNotification() {
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    companion object {
        const val CHANNEL_ID = "pi_task_channel_v2"
        const val NOTIFICATION_ID = 1001
    }
}

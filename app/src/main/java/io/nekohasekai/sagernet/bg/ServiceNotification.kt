package io.nekohasekai.sagernet.bg

import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
import android.os.Build
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.nekohasekai.sagernet.Action
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.getColorAttr
import io.nekohasekai.sagernet.ui.SwitchActivity
import io.nekohasekai.sagernet.utils.Theme
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * User can customize visibility of notification since Android 8.
 * The default visibility:
 *
 * Android 8.x: always visible due to system limitations
 * VPN:         always invisible because of VPN notification/icon
 * Other:       always visible
 *
 * See also: https://github.com/aosp-mirror/platform_frameworks_base/commit/070d142993403cc2c42eca808ff3fafcee220ac4
 */
class ServiceNotification(
    private val service: BaseService.Interface, title: String,
    channel: String, visible: Boolean = false,
) : BroadcastReceiver() {
    companion object {
        const val notificationId = 1
        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0

        fun genTitle(ent: ProxyEntity): String {
            val gn = if (DataStore.showGroupInNotification)
                SagerDatabase.groupDao.getById(ent.groupId)?.displayName() else null
            return if (gn == null) ent.displayName() else "[$gn] ${ent.displayName()}"
        }
    }

    var listenPostSpeed = SagerNet.power.isInteractive
    private var receiverRegistered = false
    private val notifyLock = Any()
    @Volatile
    private var destroyed = false

    suspend fun postNotificationSpeedUpdate(stats: SpeedDisplayData) {
        useBuilder {
            if (showDirectSpeed) {
                val speedDetail = (service as Context).getString(
                    R.string.speed_detail, service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.txRateProxy)
                    ), service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.rxRateProxy)
                    ), service.getString(
                        R.string.speed,
                        Formatter.formatFileSize(service, stats.txRateDirect)
                    ), service.getString(
                        R.string.speed,
                        Formatter.formatFileSize(service, stats.rxRateDirect)
                    )
                )
                it.setStyle(NotificationCompat.BigTextStyle().bigText(speedDetail))
                it.setContentText(speedDetail)
            } else {
                val speedSimple = (service as Context).getString(
                    R.string.traffic, service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.txRateProxy)
                    ), service.getString(
                        R.string.speed, Formatter.formatFileSize(service, stats.rxRateProxy)
                    )
                )
                it.setContentText(speedSimple)
            }
            it.setSubText(
                service.getString(
                    R.string.traffic,
                    Formatter.formatFileSize(service, stats.txTotal),
                    Formatter.formatFileSize(service, stats.rxTotal)
                )
            )
        }
        update()
    }

    suspend fun postNotificationTitle(newTitle: String) {
        useBuilder {
            it.setContentTitle(newTitle)
        }
        update()
    }

    suspend fun postNotificationWakeLockStatus(acquired: Boolean) {
        updateActions()
        useBuilder {
            it.priority =
                if (acquired) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
        }
        update()
    }

    private val showDirectSpeed = DataStore.showDirectSpeed

    private val builder = NotificationCompat.Builder(service as Context, channel)
        .setWhen(0)
        .setTicker(service.getString(R.string.forward_success))
        .setContentTitle(title)
        .setOnlyAlertOnce(true)
        .setContentIntent(SagerNet.configureIntent(service))
        .setSmallIcon(R.drawable.ic_service_active)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setPriority(if (visible) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_MIN)

    private val buildLock = Mutex()

    private suspend fun useBuilder(f: (NotificationCompat.Builder) -> Unit) {
        buildLock.withLock {
            f(builder)
        }
    }

    init {
        service as Context

        Theme.apply(app)
        Theme.apply(service)
        builder.color = service.getColorAttr(androidx.appcompat.R.attr.colorPrimary)
        builder.setOngoing(true)

        SagerNet.updateNotificationChannels()
        addActionsSync(builder)
        showSync()

        ContextCompat.registerReceiver(
            service,
            this,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun addActionsSync(target: NotificationCompat.Builder) {
        service as Context
        target.clearActions()

        val closeAction = NotificationCompat.Action.Builder(
            0, service.getText(R.string.stop), PendingIntent.getBroadcast(
                service, 0, Intent(Action.CLOSE).setPackage(service.packageName), flags
            )
        ).setShowsUserInterface(false).build()
        target.addAction(closeAction)

        val switchAction = NotificationCompat.Action.Builder(
            0, service.getString(R.string.action_switch), PendingIntent.getActivity(
                service, 0, Intent(service, SwitchActivity::class.java), flags
            )
        ).setShowsUserInterface(true).build()
        target.addAction(switchAction)

        val resetUpstreamAction = NotificationCompat.Action.Builder(
            0, service.getString(R.string.reset_connections),
            PendingIntent.getBroadcast(
                service, 0,
                Intent(Action.RESET_UPSTREAM_CONNECTIONS).setPackage(service.packageName),
                flags
            )
        ).setShowsUserInterface(false).build()
        target.addAction(resetUpstreamAction)
    }

    private suspend fun updateActions() {
        useBuilder { addActionsSync(it) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val interactive = intent.action == Intent.ACTION_SCREEN_ON
        if (service.data.state == BaseService.State.Connected) {
            listenPostSpeed = interactive
        }
        service.data.proxy?.looper?.onScreenInteractiveChanged(interactive)
    }

    private fun showSync() {
        val androidService = service as Service
        val notification = builder.build()
        if (Build.VERSION.SDK_INT >= 34) {
            if (service is ProxyService) {
                androidService.startForeground(
                    notificationId,
                    notification,
                    FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                val hasVpnConsent = android.net.VpnService.prepare(androidService) == null
                if (!hasVpnConsent) {
                    androidService.startForeground(
                        notificationId,
                        notification,
                        FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    )
                } else {
                    try {
                        androidService.startForeground(
                            notificationId,
                            notification,
                            FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
                        )
                    } catch (e: SecurityException) {
                        Logs.w(e)
                        androidService.startForeground(
                            notificationId,
                            notification,
                            FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    }
                }
            }
        } else {
            androidService.startForeground(notificationId, notification)
        }
    }

    private suspend fun update() = useBuilder {
        val notification = it.build()
        synchronized(notifyLock) {
            if (destroyed) return@useBuilder
            try {
                NotificationManagerCompat.from(service as Service).notify(notificationId, notification)
            } catch (e: SecurityException) {
                Logs.w(e)
            }
        }
    }

    fun destroy() {
        listenPostSpeed = false
        val androidService = service as Service
        synchronized(notifyLock) {
            if (destroyed) return
            destroyed = true
            runCatching {
                androidService.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            }
            runCatching {
                NotificationManagerCompat.from(androidService).cancel(notificationId)
            }
        }
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { (service as Context).unregisterReceiver(this) }
        }
    }
}

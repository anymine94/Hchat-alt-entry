package h.Hchat.hooks.items.protobuf

import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.preferences.HchatStorage

class ProtobufPacketFeature : BaseFeature() {
    @Volatile
    private var installedHook: ProtobufPacketHook? = null
    @Volatile
    private var scheduler: ProtobufPacketScheduler? = null

    override fun featureId(): String = ID

    override fun name(): String = "Protobuf"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(ProtobufPacketSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        if (scheduler == null) {
            scheduler = ProtobufPacketScheduler(context.hostContext()).also {
                ProtobufPacketSchedulerCoordinator.attach(it)
                it.start()
            }
        }
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) {
            scheduleInstall(context)
        }
    }

    @Synchronized
    override fun onFeatureDestroy(context: FeatureContext) {
        DexInstallScheduler.cancel(ID)
        ProtobufPacketRuntime.uninstall(installedHook)
        installedHook = null
        ProtobufPacketSchedulerCoordinator.detach(scheduler)
        scheduler?.shutdown()
        scheduler = null
    }

    private fun scheduleInstall(context: FeatureContext) {
        val currentScheduler = scheduler ?: return
        DexInstallScheduler.schedule(ID, name(), stage = DexInstallScheduler.Stage.WARMUP) {
            try {
                val prefs = HchatStorage.preferences(context.hostContext(), ProtobufPacketSettings.PREFS_NAME)
                val hook = ProtobufPacketHook(
                    context.hostClassLoader(),
                    context.dexFinder(),
                    prefs,
                    ProtobufPacketFileLogger(context.hostContext())
                )
                synchronized(this) {
                    if (scheduler !== currentScheduler || installedHook != null) return@schedule true
                    ProtobufPacketRuntime.install(hook)
                    installedHook = hook
                }
                currentScheduler.reload()
                true
            } catch (e: Throwable) {
                logError("Protobuf 安装失败", e)
                false
            }
        }
    }

    companion object {
        const val ID = "protobuf_packet"
    }
}

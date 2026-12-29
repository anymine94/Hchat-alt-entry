package h.Hchat.hooks.core

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.res.Configuration
import h.Hchat.hooks.api.message.WeChatMessageApi
import h.Hchat.hooks.items.conversationtabs.ConversationTabsRuntime
import h.Hchat.hooks.items.customfriendavatar.CustomFriendAvatarStore
import h.Hchat.hooks.items.customnotify.CustomNotificationRuntime
import h.Hchat.hooks.items.keywordnotify.KeywordNotificationRuntime
import h.Hchat.hooks.items.quicktoolbar.QuickToolbarNativeBridge
import h.Hchat.ui.miuix.AvatarMemoryCache
import h.Hchat.ui.miuix.liquid.ChatWallpaperBlurCache
import h.Hchat.ui.miuix.liquid.LiquidGlassDrawable
import java.lang.ref.WeakReference

internal object HchatMemoryTrimmer {
    private var appRef: WeakReference<Application>? = null
    private var callbacks: ComponentCallbacks2? = null

    @JvmStatic
    @Synchronized
    fun install(application: Application?) {
        if (application == null) return
        if (callbacks != null && appRef?.get() === application) return
        uninstall()
        val cb = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    trimCaches()
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            override fun onLowMemory() {
                trimCaches()
            }
        }
        application.registerComponentCallbacks(cb)
        appRef = WeakReference(application)
        callbacks = cb
    }

    @JvmStatic
    @Synchronized
    fun uninstall() {
        val cb = callbacks ?: return
        callbacks = null
        val app = appRef?.get()
        appRef = null
        if (app != null) {
            runCatching { app.unregisterComponentCallbacks(cb) }
        }
    }

    @JvmStatic
    fun trimCaches() {
        runCatching { AvatarMemoryCache.clear() }
        runCatching { ChatWallpaperBlurCache.clear() }
        runCatching { LiquidGlassDrawable.clearSharedShader() }
        runCatching { h.Hchat.ui.miuix.liquid.SharedChatBackdropHub.pruneStale() }
        runCatching { CustomNotificationRuntime.clearAvatarCache() }
        runCatching { KeywordNotificationRuntime.clearAvatarCache() }
        runCatching { CustomFriendAvatarStore.clearCache() }
        runCatching { ConversationTabsRuntime.clearBitmapCache() }
        runCatching { QuickToolbarNativeBridge.clearIconCache() }
        runCatching { WeChatMessageApi.clearThumbCache() }
    }
}

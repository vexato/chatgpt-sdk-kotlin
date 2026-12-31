package io.github.vexato.chatgpt

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Some devices block outbound sockets when a Custom Tab covers the calling app. Observe the
 * initiating task before launching, so a fast return cannot be missed. Retain only the application
 * and a task/class pair, including across recreation.
 */
internal class BrowserReturn
private constructor(
    private val app: Application,
    private val task: Int,
    private val type: Class<out Activity>,
) : Application.ActivityLifecycleCallbacks {
    private val resumed = MutableStateFlow(false)

    private fun matches(activity: Activity) = activity.taskId == task && activity.javaClass == type

    override fun onActivityResumed(activity: Activity) {
        if (matches(activity)) resumed.value = true
    }

    override fun onActivityPaused(activity: Activity) {
        if (matches(activity)) resumed.value = false
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    suspend fun awaitResume() {
        resumed.first { it }
        // Let onResume and its synchronous lifecycle callbacks finish before using the network.
        withContext(Dispatchers.Main) { Unit }
    }

    companion object {
        suspend fun <T> observe(
            host: WeakReference<Activity>,
            block: suspend (BrowserReturn) -> T,
        ): T {
            val observer =
                withContext(Dispatchers.Main.immediate) {
                    val activity =
                        host.get()?.takeUnless { it.isFinishing || it.isDestroyed }
                            ?: throw ChatGPTException(ErrorKind.AuthenticationCancelled)
                    BrowserReturn(activity.application, activity.taskId, activity.javaClass)
                }
            observer.app.registerActivityLifecycleCallbacks(observer)
            return try {
                block(observer)
            } finally {
                observer.app.unregisterActivityLifecycleCallbacks(observer)
            }
        }
    }
}

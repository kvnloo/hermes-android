package com.hermesagent.hermes_android.appfunctions

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.appfunctions.AppFunctionData
import androidx.appfunctions.AppFunctionManager
import androidx.appfunctions.AppFunctionSearchSpec
import androidx.appfunctions.ExecuteAppFunctionRequest
import androidx.appfunctions.ExecuteAppFunctionResponse
import androidx.appfunctions.ExperimentalAppFunctionsApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Debug builds only: discovers and runs this app's own AppFunctions through
 * the platform, the way an agent would. Android lets an app call the
 * AppFunctions in its own package without EXECUTE_APP_FUNCTIONS, so this
 * exercises the real path (AppSearch index, system binding of
 * HermesAppFunctionService, the generated dispatcher) on any Android 16
 * device. Only holders of DUMP (adb shell) can send the broadcast:
 *
 *   adb shell am broadcast -a com.hermesagent.hermes_android.debug.APP_FUNCTIONS_PROBE \
 *     -n <package>/com.hermesagent.hermes_android.appfunctions.AppFunctionsProbeReceiver \
 *     --es fn addKanbanTask --es args '{"title":"x"}'
 *
 * Results go to logcat under the tag HermesAfProbe.
 */
class AppFunctionsProbeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val fn = intent.getStringExtra("fn")
        val args = intent.getStringExtra("args")?.let(::JSONObject) ?: JSONObject()
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                probe(context.applicationContext, fn, args)
            } catch (e: Exception) {
                Log.i(TAG, "probe failed: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    @OptIn(ExperimentalAppFunctionsApi::class)
    private suspend fun probe(context: Context, fn: String?, args: JSONObject) {
        Log.i(TAG, "sdk=${Build.VERSION.SDK_INT}")
        val manager = AppFunctionManager.getInstance(context)
        if (manager == null) {
            Log.i(TAG, "AppFunctionManager unavailable: AppFunctions not supported on this device")
            return
        }
        val found = manager.searchAppFunctions(AppFunctionSearchSpec(setOf(context.packageName)))
        Log.i(TAG, "discovered ${found.size} functions")
        for (m in found.sortedBy { it.id }) {
            Log.i(TAG, "fn ${m.id} params=${m.parameters.map { it.name }} access=${m.accessLevel}")
        }
        if (fn == null) return
        val metadata = found.firstOrNull { it.id.endsWith("#$fn") }
        if (metadata == null) {
            Log.i(TAG, "no function named $fn")
            return
        }
        val data = AppFunctionData.Builder(metadata.parameters, metadata.components).apply {
            for (key in args.keys()) setString(key, args.getString(key))
        }.build()
        val response = manager.executeAppFunction(
            ExecuteAppFunctionRequest(context.packageName, metadata.id, data)
        )
        when (response) {
            is ExecuteAppFunctionResponse.Success ->
                Log.i(TAG, "result $fn: ${response.returnValue}")
            is ExecuteAppFunctionResponse.Error ->
                Log.i(TAG, "error $fn: ${response.error.javaClass.simpleName}: ${response.error.errorMessage}")
            else -> Log.i(TAG, "response $fn: $response")
        }
    }

    private companion object {
        const val TAG = "HermesAfProbe"
    }
}

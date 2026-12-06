package ai.antigem.data.localllm

import android.content.Context
import android.os.Build
import ai.antigem.data.preferences.AuthPreferences

/** Where on-device models can run. */
object LocalLlm {
    /**
     * True when the On-device agent can work with the current server: the bridge runs on this phone in Termux mode
     * (it downloads the runtime and models into its home, which this app reads), on a processor LiteRT-LM supports.
     */
    fun availableHere(context: Context): Boolean {
        val abiOk = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }
        val chroot = ai.antigem.BuildConfig.HAS_CHROOT && AuthPreferences(context).isChrootModeSync()
        return abiOk && !chroot && !AuthPreferences.isRemoteEndpoint()
    }
}

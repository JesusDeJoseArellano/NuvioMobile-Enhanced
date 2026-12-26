@file:OptIn(ExperimentalForeignApi::class)

package com.nuvio.app.features.player.losslesscast

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.get
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.UByteVar
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.darwin.NSObject

private const val SERVICE = "_losslesscaster._tcp."
private const val INTERNET_ADDRESS = 2 // AF_INET, in the second byte of a sockaddr on Apple systems

/** Finds TVs with Bonjour, the only way iOS lets an ordinary app look around the network. Main thread only. */
internal class LosslessCastFinder(private val onChanged: () -> Unit) {
    private val services = mutableListOf<NSNetService>()
    private val found = LinkedHashMap<String, LosslessCastDevice>()
    private var browser: NSNetServiceBrowser? = null

    val devices: List<LosslessCastDevice> get() = found.values.toList()

    private val resolving = object : NSObject(), NSNetServiceDelegateProtocol {
        override fun netServiceDidResolveAddress(sender: NSNetService) {
            val host = sender.addresses.orEmpty().firstNotNullOfOrNull { (it as? NSData)?.ipv4() } ?: return
            found[sender.name] = LosslessCastDevice("", sender.name, host)
            onChanged()
        }
    }

    private val browsing = object : NSObject(), NSNetServiceBrowserDelegateProtocol {
        @ObjCSignatureOverride
        override fun netServiceBrowser(browser: NSNetServiceBrowser, didFindService: NSNetService, moreComing: Boolean) {
            services += didFindService
            didFindService.delegate = resolving
            didFindService.resolveWithTimeout(5.0)
        }

        @ObjCSignatureOverride
        override fun netServiceBrowser(browser: NSNetServiceBrowser, didRemoveService: NSNetService, moreComing: Boolean) {
            services.removeAll { it.name == didRemoveService.name }
            if (found.remove(didRemoveService.name) != null) onChanged()
        }
    }

    fun start() {
        if (browser != null) return
        browser = NSNetServiceBrowser().also {
            it.delegate = browsing
            it.searchForServicesOfType(SERVICE, inDomain = "local.")
        }
    }

    fun stop() {
        browser?.stop()
        browser = null
        services.forEach { it.stop() }
        services.clear()
        found.clear()
    }

    private fun NSData.ipv4(): String? {
        if (length < 8uL) return null
        val address = bytes?.reinterpret<UByteVar>() ?: return null
        if (address[1].toInt() != INTERNET_ADDRESS) return null
        return (4..7).joinToString(".") { address[it].toString() }
    }
}

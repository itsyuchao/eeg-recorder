package org.eegrecorder

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * Announces the relay on the local network the same way the vendor app does
 * ("_EdigRPC._tcp", name = our ID, TXT txtvers=1), but with our port, so the desktop can find it.
 */
class Mdns(context: Context) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var listener: NsdManager.RegistrationListener? = null

    fun register(name: String, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Edi.MDNS_TYPE
            this.port = port
            setAttribute("txtvers", "1")
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                RelayState.mdnsName = info.serviceName
                if (info.serviceName != name) {
                    EventLog.log("WARNING: mDNS renamed us to ${info.serviceName} (expected $name); GetState will not match")
                }
                EventLog.log("mDNS announced: ${info.serviceName} ${Edi.MDNS_TYPE} port $port")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                RelayState.mdnsName = "FAILED ($errorCode)"
                EventLog.log("mDNS announcement FAILED, code $errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                EventLog.log("mDNS announcement removed")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                EventLog.log("mDNS removal failed, code $errorCode")
            }
        }
        listener = l
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun unregister() {
        listener?.let {
            try {
                nsd.unregisterService(it)
            } catch (e: Exception) {
                EventLog.log("mDNS removal error: $e")
            }
        }
        listener = null
    }
}

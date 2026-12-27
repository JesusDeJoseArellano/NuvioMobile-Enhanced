package app.losslesscaster.tv;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;

/** Announces this TV with Bonjour, which is how iPhones find it. */
final class Announcer {
    private final NsdManager manager;
    private NsdManager.RegistrationListener listener;

    Announcer(Context c) {
        manager = (NsdManager) c.getSystemService(Context.NSD_SERVICE);
    }

    void start(String name) {
        if (manager == null || listener != null) return;
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        info.setServiceType("_losslesscaster._tcp");
        info.setPort(LinkServer.PORT);
        listener = new NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(NsdServiceInfo i) {}
            @Override public void onRegistrationFailed(NsdServiceInfo i, int error) {}
            @Override public void onServiceUnregistered(NsdServiceInfo i) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo i, int error) {}
        };
        try {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (RuntimeException e) {
            listener = null; // the TV can still be reached by its address
        }
    }

    void stop() {
        if (listener == null) return;
        try {
            manager.unregisterService(listener);
        } catch (RuntimeException e) {
            // it was never registered
        }
        listener = null;
    }
}

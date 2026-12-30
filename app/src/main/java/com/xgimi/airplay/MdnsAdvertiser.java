package com.xgimi.airplay;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;

import java.util.Map;

/**
 * Broadcasts _airplay._tcp and _raop._tcp Bonjour/mDNS services using Android NsdManager
 * so iPhones on the same Wi-Fi immediately discover the XGIMI projector in Screen Mirroring.
 */
public final class MdnsAdvertiser {

    private static final String TAG = "MdnsAdvertiser";
    private static final String TYPE_AIRPLAY = "_airplay._tcp.";
    private static final String TYPE_RAOP = "_raop._tcp.";

    private final NsdManager nsdManager;
    private NsdManager.RegistrationListener airplayListener;
    private NsdManager.RegistrationListener raopListener;
    private volatile boolean registered = false;

    public MdnsAdvertiser(Context context) {
        this.nsdManager = (NsdManager) context.getApplicationContext()
                .getSystemService(Context.NSD_SERVICE);
    }

    public synchronized void registerServices(
            String displayName,
            String hwAddrNoColons,
            int airplayPort,
            int raopPort,
            Map<String, String> airplayTxt,
            Map<String, String> raopTxt
    ) {
        unregisterAll();
        if (nsdManager == null) {
            Log.e(TAG, "NsdManager unavailable on this device");
            return;
        }

        // 1. Register _airplay._tcp
        NsdServiceInfo airplayInfo = new NsdServiceInfo();
        airplayInfo.setServiceName(displayName);
        airplayInfo.setServiceType(TYPE_AIRPLAY);
        airplayInfo.setPort(airplayPort);
        for (Map.Entry<String, String> entry : airplayTxt.entrySet()) {
            airplayInfo.setAttribute(entry.getKey(), entry.getValue());
        }

        airplayListener = new SimpleRegListener("AirPlay");
        try {
            nsdManager.registerService(airplayInfo, NsdManager.PROTOCOL_DNS_SD, airplayListener);
        } catch (Exception e) {
            Log.e(TAG, "Failed to register _airplay._tcp", e);
            airplayListener = null;
        }

        // 2. Register _raop._tcp (format: <MAC_NO_COLONS>@<Name>)
        NsdServiceInfo raopInfo = new NsdServiceInfo();
        raopInfo.setServiceName(hwAddrNoColons + "@" + displayName);
        raopInfo.setServiceType(TYPE_RAOP);
        raopInfo.setPort(raopPort);
        for (Map.Entry<String, String> entry : raopTxt.entrySet()) {
            raopInfo.setAttribute(entry.getKey(), entry.getValue());
        }

        raopListener = new SimpleRegListener("RAOP");
        try {
            nsdManager.registerService(raopInfo, NsdManager.PROTOCOL_DNS_SD, raopListener);
        } catch (Exception e) {
            Log.e(TAG, "Failed to register _raop._tcp", e);
            raopListener = null;
        }

        registered = (airplayListener != null || raopListener != null);
    }

    public synchronized void unregisterAll() {
        if (nsdManager == null) {
            return;
        }
        if (airplayListener != null) {
            try {
                nsdManager.unregisterService(airplayListener);
            } catch (Exception ignored) {
            }
            airplayListener = null;
        }
        if (raopListener != null) {
            try {
                nsdManager.unregisterService(raopListener);
            } catch (Exception ignored) {
            }
            raopListener = null;
        }
        registered = false;
    }

    public boolean isRegistered() {
        return registered;
    }

    private static final class SimpleRegListener implements NsdManager.RegistrationListener {
        private final String label;

        SimpleRegListener(String label) {
            this.label = label;
        }

        @Override
        public void onRegistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
            Log.e(TAG, label + " mDNS registration failed: code=" + errorCode);
        }

        @Override
        public void onUnregistrationFailed(NsdServiceInfo serviceInfo, int errorCode) {
            Log.w(TAG, label + " mDNS unregistration failed: code=" + errorCode);
        }

        @Override
        public void onServiceRegistered(NsdServiceInfo serviceInfo) {
            Log.i(TAG, label + " mDNS registered: " + serviceInfo.getServiceName()
                    + " port=" + serviceInfo.getPort());
        }

        @Override
        public void onServiceUnregistered(NsdServiceInfo serviceInfo) {
            Log.i(TAG, label + " mDNS unregistered: " + serviceInfo.getServiceName());
        }
    }
}

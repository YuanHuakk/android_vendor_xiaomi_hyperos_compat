// SPDX-License-Identifier: Apache-2.0

package com.android.server.app;

import static android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET;
import static android.net.NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED;
import static android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN;
import static android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED;
import static android.net.NetworkCapabilities.TRANSPORT_WIFI;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.util.Slog;

import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import vendor.infinityx.wifi.DriverLatencySnapshot;
import vendor.infinityx.wifi.IAthensWlanReadback;
import vendor.infinityx.wifi.RoamTriggerSnapshot;

/**
 * Samples a selected game's default WLAN route and the primary STA's actual roam threshold.
 * The owner supplies an authenticated foreground UID and uses one handler for all entry points.
 */
final class AthensGameWlanReadback {
    private static final String TAG = "AthensGameWlanReadback";
    private static final String SERVICE = IAthensWlanReadback.DESCRIPTOR + "/default";

    // A zero field means this particular driver reading is unavailable.
    record Observation(int gameUid, Network network, String interfaceName, int interfaceIndex,
            int roamTriggerDbm, int driverLatencyLevel, boolean networkValidated,
            long routeGeneration) {}

    private enum WifiState { UNAVAILABLE, UNVALIDATED, VALIDATED }

    private record Route(Network network, String interfaceName, WifiState wifi, long generation) {}

    private final ConnectivityManager mConnectivity;
    private final WifiManager mWifi;
    private final Handler mHandler;
    private final Executor mWorker;

    @Nullable private UidNetworkCallback mCurrent;
    private boolean mReadInFlight;

    /** The worker runs independently of the owner handler and Binder caller identity. */
    AthensGameWlanReadback(ConnectivityManager connectivity, WifiManager wifi, Handler handler,
            Executor worker) {
        mConnectivity = Objects.requireNonNull(connectivity);
        mWifi = Objects.requireNonNull(wifi);
        mHandler = Objects.requireNonNull(handler);
        mWorker = Objects.requireNonNull(worker);
    }

    /** Selects the exact app UID, including its user. The owner clears this when the game exits. */
    boolean trackGameUid(int gameUid) {
        if (!UserHandle.isApp(gameUid)) {
            throw new IllegalArgumentException("Expected an application UID");
        }
        if (mCurrent != null && mCurrent.gameUid == gameUid) {
            return true;
        }
        stopTracking();
        final UidNetworkCallback callback = new UidNetworkCallback(gameUid);
        try {
            mConnectivity.registerDefaultNetworkCallbackForUid(gameUid, callback, mHandler);
            mCurrent = callback;
            return true;
        } catch (RuntimeException e) {
            Slog.w(TAG, "Could not track the game default network", e);
            return false;
        }
    }

    void stopTracking() {
        final UidNetworkCallback callback = mCurrent;
        mCurrent = null;
        if (callback != null) {
            try {
                mConnectivity.unregisterNetworkCallback(callback);
            } catch (RuntimeException e) {
                Slog.w(TAG, "Could not release the game default network callback", e);
            }
        }
    }

    /** Checks only the handler-owned route generation. No service or driver query runs here. */
    boolean isCurrent(Observation observation) {
        final UidNetworkCallback callback = mCurrent;
        final Route route = callback == null ? null : callback.route();
        return route != null && callback.gameUid == observation.gameUid
                && route.generation == observation.routeGeneration
                && route.network.equals(observation.network)
                && route.interfaceName.equals(observation.interfaceName)
                && (route.wifi == WifiState.VALIDATED) == observation.networkValidated;
    }

    /** Returns null through the callback if the observation cannot be confirmed. */
    void read(Consumer<Observation> onResult) {
        final UidNetworkCallback callback = mCurrent;
        final Route route = callback == null ? null : callback.route();
        if (mReadInFlight || route == null) {
            onResult.accept(null);
            return;
        }
        mReadInFlight = true;
        try {
            mWorker.execute(() -> {
                final Observation result = readPrimarySta(callback.gameUid, route);
                mHandler.post(() -> {
                    mReadInFlight = false;
                    onResult.accept(mCurrent == callback && route.equals(callback.route())
                            ? result : null);
                });
            });
        } catch (RejectedExecutionException e) {
            mReadInFlight = false;
            onResult.accept(null);
        }
    }

    @Nullable
    private Observation readPrimarySta(int gameUid, Route route) {
        try {
            final int index = getPrimaryInterfaceIndex(route);
            if (index <= 0) {
                return null;
            }
            final IBinder binder = ServiceManager.checkService(SERVICE);
            if (binder == null) {
                return null;
            }
            final IAthensWlanReadback service = IAthensWlanReadback.Stub.asInterface(binder);
            final int dbm = readRoamTrigger(service, route.interfaceName, index);
            final int level = readDriverLatency(service, route.interfaceName, index);
            if ((dbm == 0 && level == 0) || getPrimaryInterfaceIndex(route) != index) {
                return null;
            }
            return new Observation(gameUid, route.network, route.interfaceName, index,
                    dbm, level, route.wifi == WifiState.VALIDATED, route.generation);
        } catch (SocketException | RuntimeException e) {
            // Connectivity and Wi-Fi framework APIs wrap Binder failures in RuntimeException.
            return null;
        }
    }

    private int readRoamTrigger(IAthensWlanReadback service, String interfaceName, int index) {
        try {
            final RoamTriggerSnapshot result = service.getRoamTriggerSnapshot(interfaceName);
            if (result != null && interfaceName.equals(result.interfaceName)
                    && result.interfaceIndex == index
                    && result.roamTriggerDbm >= -100 && result.roamTriggerDbm <= -50) {
                return result.roamTriggerDbm;
            }
        } catch (RemoteException | RuntimeException e) {
            // Report this individual read as unavailable.
        }
        return 0;
    }

    private int readDriverLatency(IAthensWlanReadback service, String interfaceName, int index) {
        try {
            if (service.getInterfaceVersion() < 2) {
                return 0;
            }
            final DriverLatencySnapshot result = service.getDriverLatencySnapshot(interfaceName);
            if (result != null && interfaceName.equals(result.interfaceName)
                    && result.interfaceIndex == index
                    && result.driverLatencyLevel >= 1 && result.driverLatencyLevel <= 4) {
                return result.driverLatencyLevel;
            }
        } catch (RemoteException | RuntimeException e) {
            // V1 and unavailable drivers still provide any independently verified roam threshold.
        }
        return 0;
    }

    private int getPrimaryInterfaceIndex(Route route) throws SocketException {
        final LinkProperties link = mConnectivity.getLinkProperties(route.network);
        if (link == null || !route.interfaceName.equals(link.getInterfaceName())
                || route.wifi != getWifiState(mConnectivity.getNetworkCapabilities(route.network))
                || !route.network.equals(mWifi.getCurrentNetwork())) {
            return -1;
        }
        final NetworkInterface iface = NetworkInterface.getByName(route.interfaceName);
        return iface == null ? -1 : iface.getIndex();
    }

    private static WifiState getWifiState(@Nullable NetworkCapabilities capabilities) {
        if (capabilities == null || !capabilities.hasTransport(TRANSPORT_WIFI)
                || capabilities.getTransportTypes().length != 1
                || !capabilities.hasCapability(NET_CAPABILITY_NOT_VPN)
                || !capabilities.hasCapability(NET_CAPABILITY_NOT_SUSPENDED)
                || !capabilities.hasCapability(NET_CAPABILITY_INTERNET)) {
            return WifiState.UNAVAILABLE;
        }
        return capabilities.hasCapability(NET_CAPABILITY_VALIDATED)
                ? WifiState.VALIDATED : WifiState.UNVALIDATED;
    }

    private final class UidNetworkCallback extends ConnectivityManager.NetworkCallback {
        final int gameUid;
        @Nullable private Network mNetwork;
        @Nullable private String mInterfaceName;
        private WifiState mWifiState = WifiState.UNAVAILABLE;
        private boolean mBlocked = true;
        private long mGeneration;

        UidNetworkCallback(int gameUid) {
            this.gameUid = gameUid;
        }

        @Nullable
        Route route() {
            if (mNetwork == null || mBlocked || mWifiState == WifiState.UNAVAILABLE
                    || mInterfaceName == null || mInterfaceName.isEmpty()) {
                return null;
            }
            return new Route(mNetwork, mInterfaceName, mWifiState, mGeneration);
        }

        private boolean isCurrent(Network network) {
            return mCurrent == this && network.equals(mNetwork);
        }

        private void resetRoute(@Nullable Network network) {
            mNetwork = network;
            mInterfaceName = null;
            mWifiState = WifiState.UNAVAILABLE;
            mBlocked = true;
            mGeneration++;
        }

        @Override
        public void onAvailable(@NonNull Network network) {
            if (mCurrent == this) {
                resetRoute(network);
            }
        }

        @Override
        public void onLost(@NonNull Network network) {
            if (isCurrent(network)) {
                resetRoute(null);
            }
        }

        @Override
        public void onCapabilitiesChanged(@NonNull Network network,
                @NonNull NetworkCapabilities capabilities) {
            final WifiState state = getWifiState(capabilities);
            if (isCurrent(network) && mWifiState != state) {
                mWifiState = state;
                mGeneration++;
            }
        }

        @Override
        public void onLinkPropertiesChanged(@NonNull Network network,
                @NonNull LinkProperties link) {
            final String iface = link.getInterfaceName();
            if (isCurrent(network) && !Objects.equals(mInterfaceName, iface)) {
                mInterfaceName = iface;
                mGeneration++;
            }
        }

        @Override
        public void onBlockedStatusChanged(@NonNull Network network, boolean blocked) {
            if (isCurrent(network) && mBlocked != blocked) {
                mBlocked = blocked;
                mGeneration++;
            }
        }
    }
}

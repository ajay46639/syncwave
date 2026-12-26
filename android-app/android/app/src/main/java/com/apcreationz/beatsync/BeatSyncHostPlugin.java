package com.apcreationz.beatsync;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.IOException;
import java.net.ServerSocket;

@CapacitorPlugin(name = "BeatSyncHost")
public class BeatSyncHostPlugin extends Plugin {
    private static BeatSyncServer serverInstance = null;

    private static int choosePort(int preferred) {
        try (ServerSocket socket = new ServerSocket(preferred)) {
            socket.setReuseAddress(true);
            return preferred;
        } catch (IOException busy) {
            try (ServerSocket fallback = new ServerSocket(0)) {
                fallback.setReuseAddress(true);
                return fallback.getLocalPort();
            } catch (IOException e) {
                return preferred;
            }
        }
    }

    @PluginMethod
    public void startServer(PluginCall call) {
        if (serverInstance != null) {
            call.resolve(buildStatusObject(true));
            return;
        }
        int port = choosePort(8000);
        try {
            BeatSyncServer server = new BeatSyncServer(getContext(), port);
            // 0 timeout prevents NanoWSD from dropping idle WebSocket clients
            server.start(0, false);
            serverInstance = server;
            call.resolve(buildStatusObject(true));
        } catch (IOException e) {
            // Retry once on an ephemeral free port
            try {
                int fallbackPort = choosePort(0);
                BeatSyncServer server = new BeatSyncServer(getContext(), fallbackPort);
                server.start(0, false);
                serverInstance = server;
                call.resolve(buildStatusObject(true));
            } catch (IOException retryErr) {
                call.reject("Failed to start embedded host server: " + retryErr.getMessage(), retryErr);
            }
        }
    }

    @PluginMethod
    public void stopServer(PluginCall call) {
        if (serverInstance != null) {
            try {
                serverInstance.stop();
            } catch (Exception ignored) {
            }
            serverInstance = null;
        }
        JSObject ret = new JSObject();
        ret.put("running", false);
        call.resolve(ret);
    }

    @PluginMethod
    public void getStatus(PluginCall call) {
        call.resolve(buildStatusObject(serverInstance != null));
    }

    private JSObject buildStatusObject(boolean running) {
        JSObject ret = new JSObject();
        ret.put("running", running);
        if (running && serverInstance != null) {
            ret.put("ip", BeatSyncServer.getLocalIpAddress());
            ret.put("port", serverInstance.getPort());
            ret.put("url", serverInstance.getLanUrl());
        }
        return ret;
    }
}


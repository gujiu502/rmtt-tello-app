package com.rmtt.controller;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Offline emulator preview. Manifest for this separate APK has no network permission. */
final class PreviewTelloClient extends TelloClient {
    @Override public void startRcLoop() { }
    @Override public void listenExtOnly(int ms) { }
    @Override public void connect(ConnListener callback) {
        connected = true;
        lastBattery = 76;
        if (onConnectionChanged != null) onConnectionChanged.onChange(true,"仅本地模拟连接");
        if (callback != null && callback != onConnectionChanged) callback.onChange(true,"仅本地模拟连接");
        if (onState != null) onState.onState(snapshotState());
    }
    @Override public String sendCommand(String command,int timeoutMs) {
        if(!connected) return "本地预览：未连接";
        cmdSent.incrementAndGet();
        if("land".equals(command) || "emergency".equals(command)) { flying=false; landing=false; }
        return "本地预览：" + command + " · 未发送";
    }
    @Override public void commandAsync(String command,int timeoutMs,Consumer<String> done) {
        String reply=sendCommand(command,timeoutMs);
        if(done!=null) done.accept(reply);
    }
    @Override public void sendExt(String cmd,int timeoutMs) { sendCommand(cmd,timeoutMs); }
    @Override public void disconnect(boolean emergencyIfFlying) {
        connected=false; flying=false;
        super.disconnect(false);
    }
    @Override public Map<String,Float> snapshotState() {
        Map<String,Float> o = new HashMap<>();
        if(connected){ o.put("bat",76f); o.put("h",12f); o.put("time",8f); o.put("roll",0f); o.put("pitch",0f); }
        return o;
    }
    @Override public Map<String,String> queryValues() {
        Map<String,String> o = new HashMap<>();
        if(connected){ o.put("h","12"); o.put("time","8"); }
        return o;
    }
}

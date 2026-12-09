package com.home.dash;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 一帧看板数据的纯数据模型 */
public class Snapshot {

    // 音乐
    public String title = "", artist = "", album = "", status = "idle", cover = "";
    public int cur = -1;
    public List<String> lines = new ArrayList<>();
    public List<Double> times = new ArrayList<>();
    public double pos = 0, duration = 0, musicTs = 0;
    public boolean synced = false;
    public double serverTime = 0;

    // 主机
    public double hCpu = 0, hMem = 0, hDisk = 0;
    public long netDown = 0, netUp = 0;
    public String uptime = "", hostName = "", hCpuModel = "";
    public int cores = 0;
    public double hMemTotal = 0;

    // NAS
    public boolean nasOnline = false;
    public String nasName = "", nasCpuModel = "", nasUptime = "";
    public double nasCpu = 0, nasMem = 0, nasDisk = 0;
    public double nasMemUsed = 0, nasMemTotal = 0, nasDiskUsed = 0, nasDiskTotal = 0;
    public double nasLoad = 0, nasTemp = 0;
    public int nasCores = 0;

    // 虚拟机
    public static class VM {
        public String name = "";
        public int vcpu = 0;
        public double cpu = 0, memMB = 0;
    }
    public List<VM> vms = new ArrayList<>();

    // 网络
    public String ip = "", isp = "", region = "";
    public List<Object[]> latency = new ArrayList<>();   // {String name, Double ms}
    public int loss = 0;

    // 平板
    public boolean tabOnline = false;
    public Integer battery = null;
    public Double tabCpu = null, tabMem = null, tabTemp = null;
    public boolean charging = false;

    // 天气
    public boolean hasWeather = false;
    public int wTemp = 0, wHigh = 0, wLow = 0, wCode = 0;
    public Integer wHum = null;
    public String wDesc = "", wCity = "";

    public boolean connected = false;

    /** 用平板直连 NAS 接口的返回覆盖 NAS 数据；online=false 时标记 NAS 离线 */
    public static void applyNas(Snapshot s, String nasJson, boolean online) {
        if (nasJson == null || nasJson.isEmpty() || !online) {
            s.nasOnline = false;
            return;
        }
        try {
            JSONObject n = new JSONObject(nasJson);
            s.nasOnline = n.optBoolean("online", true);
            s.nasName = n.optString("name", "");
            s.nasCpuModel = n.optString("cpuModel", "");
            s.nasCores = n.optInt("cores", 0);
            s.nasCpu = n.optDouble("cpu", 0);
            s.nasMem = n.optDouble("mem", 0);
            s.nasDisk = n.optDouble("disk", 0);
            s.nasMemUsed = n.optDouble("memUsed", 0);
            s.nasMemTotal = n.optDouble("memTotal", 0);
            s.nasDiskUsed = n.optDouble("diskUsed", 0);
            s.nasDiskTotal = n.optDouble("diskTotal", 0);
            s.nasLoad = n.optDouble("load1", 0);
            s.nasUptime = n.optString("uptime", "");
            if (!n.isNull("temp")) s.nasTemp = n.optDouble("temp", 0);
        } catch (Exception ignored) {
            s.nasOnline = false;
        }
    }

    public static Snapshot parse(String allJson, String weatherJson) {
        Snapshot s = new Snapshot();
        try {
            JSONObject d = new JSONObject(allJson);
            s.connected = true;
            s.serverTime = d.optDouble("serverTime", 0);

            JSONObject m = d.optJSONObject("music");
            if (m != null) {
                s.title = m.optString("title", "");
                s.artist = m.optString("artist", "");
                s.album = m.optString("album", "");
                s.status = m.optString("status", "idle");
                s.cover = m.optString("cover", "");
                s.cur = m.optInt("cur", -1);
                s.pos = m.optDouble("pos", 0);
                s.duration = m.optDouble("duration", 0);
                s.synced = m.optBoolean("synced", false);
                s.musicTs = m.optDouble("ts", 0);
                JSONArray ln = m.optJSONArray("lines");
                if (ln != null) {
                    for (int i = 0; i < ln.length(); i++) s.lines.add(ln.optString(i));
                }
                JSONArray tm = m.optJSONArray("times");
                if (tm != null) {
                    for (int i = 0; i < tm.length(); i++) s.times.add(tm.optDouble(i, 0));
                }
            }

            JSONObject metrics = d.optJSONObject("metrics");
            if (metrics != null) {
                JSONObject h = metrics.optJSONObject("host");
                if (h != null) {
                    s.hCpu = h.optDouble("cpu", 0);
                    s.hMem = h.optDouble("mem", 0);
                    s.hDisk = h.optDouble("disk", 0);
                    s.netDown = h.optLong("netDown", 0);
                    s.netUp = h.optLong("netUp", 0);
                    s.uptime = h.optString("uptime", "");
                    s.hostName = h.optString("name", "");
                    s.cores = h.optInt("cores", 0);
                    s.hCpuModel = h.optString("cpuModel", "");
                    s.hMemTotal = h.optDouble("memTotal", 0);
                }
                JSONObject nas = metrics.optJSONObject("nas");
                if (nas != null) {
                    s.nasOnline = nas.optBoolean("online", false);
                    s.nasName = nas.optString("name", "");
                    s.nasCpuModel = nas.optString("cpuModel", "");
                    s.nasCores = nas.optInt("cores", 0);
                    s.nasCpu = nas.optDouble("cpu", 0);
                    s.nasMem = nas.optDouble("mem", 0);
                    s.nasDisk = nas.optDouble("disk", 0);
                    s.nasMemUsed = nas.optDouble("memUsed", 0);
                    s.nasMemTotal = nas.optDouble("memTotal", 0);
                    s.nasDiskUsed = nas.optDouble("diskUsed", 0);
                    s.nasDiskTotal = nas.optDouble("diskTotal", 0);
                    s.nasLoad = nas.optDouble("load1", 0);
                    s.nasUptime = nas.optString("uptime", "");
                    if (!nas.isNull("temp")) s.nasTemp = nas.optDouble("temp", 0);
                }
                JSONArray vms = metrics.optJSONArray("vms");
                if (vms != null) {
                    for (int i = 0; i < vms.length(); i++) {
                        JSONObject v = vms.optJSONObject(i);
                        if (v == null) continue;
                        VM vm = new VM();
                        vm.name = v.optString("name", "");
                        vm.vcpu = v.optInt("vcpu", 0);
                        vm.cpu = v.optDouble("cpu", 0);
                        vm.memMB = v.optDouble("memMB", 0);
                        s.vms.add(vm);
                    }
                }
                JSONObject net = metrics.optJSONObject("net");
                if (net != null) {
                    s.ip = net.optString("ip", "");
                    s.isp = net.optString("isp", "");
                    s.region = net.optString("region", "");
                    s.loss = net.optInt("loss", 0);
                    JSONArray lat = net.optJSONArray("latency");
                    if (lat != null) {
                        for (int i = 0; i < lat.length(); i++) {
                            JSONObject it = lat.optJSONObject(i);
                            if (it == null) continue;
                            double ms = it.isNull("ms") ? -1 : it.optDouble("ms", -1);
                            s.latency.add(new Object[]{it.optString("name", ""), ms});
                        }
                    }
                }
            }

            JSONObject tab = d.optJSONObject("tablet");
            if (tab != null) {
                s.tabOnline = tab.optBoolean("online", false);
                if (!tab.isNull("battery")) s.battery = tab.optInt("battery");
                if (!tab.isNull("cpu")) s.tabCpu = tab.optDouble("cpu");
                if (!tab.isNull("mem")) s.tabMem = tab.optDouble("mem");
                if (!tab.isNull("temp")) s.tabTemp = tab.optDouble("temp");
                s.charging = tab.optBoolean("charging", false);
            }
        } catch (Exception ignored) {
        }

        try {
            JSONObject w = new JSONObject(weatherJson);
            if (w.has("temp")) {
                s.hasWeather = true;
                s.wTemp = w.optInt("temp", 0);
                s.wHigh = w.optInt("high", 0);
                s.wLow = w.optInt("low", 0);
                s.wCode = w.optInt("code", 0);
                s.wDesc = w.optString("desc", "");
                s.wCity = w.optString("city", "");
                if (!w.isNull("humidity")) s.wHum = w.optInt("humidity");
            }
        } catch (Exception ignored) {
        }
        return s;
    }
}

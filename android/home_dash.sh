#!/system/bin/sh
# 开机抢占默认桌面：在中兴桌面启动之前就把「桌面看板」设为默认并拉起
# 时序参考（实测）：Magisk service.d 约在 uptime 11s 启动，
#   uptime 18s 写入 default_home，uptime 27s 系统 boot_completed。
#   中兴桌面会在 boot_completed 后约 4s 自己抢一次前台，这里抢先压制并拉回看板。

LOG=/data/local/tmp/home_dash.log
DASH=com.home.dash
ZTE=com.zte.mifavor.launcher

: > "$LOG"
echo "start $(date) uptime=$(cut -d' ' -f1 /proc/uptime)" >> "$LOG"

# 1) 等 system_server / settings 可用（最早能改设置与包状态的时刻）
i=0
while [ $i -lt 240 ]; do
    settings get secure default_home >/dev/null 2>&1 && break
    i=$((i + 1))
    sleep 0.5
done
echo "settings ready $(date) uptime=$(cut -d' ' -f1 /proc/uptime)" >> "$LOG"

# 2) 系统拉起点屏之前先改默认桌面
settings put secure default_home $DASH
cmd package set-home-activity $DASH/.MainActivity

prev=""
# 3) 开机完成前直接启动看板组件（不用 HOME intent，避免系统还没刷新默认桌面时解析到中兴桌面）
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    f=$(dumpsys window 2>/dev/null | grep -m1 mCurrentFocus)
    if [ "$f" != "$prev" ]; then
        echo "focus $(date) uptime=$(cut -d' ' -f1 /proc/uptime) $f" >> "$LOG"
        prev="$f"
    fi
    am start -n $DASH/.MainActivity >/dev/null 2>&1
    sleep 0.4
done
echo "boot_completed $(date) uptime=$(cut -d' ' -f1 /proc/uptime)" >> "$LOG"

settings put secure default_home $DASH
cmd package set-home-activity $DASH/.MainActivity
input keyevent KEYCODE_WAKEUP >/dev/null 2>&1
am start -n $DASH/.MainActivity >/dev/null 2>&1

# 4) 开机后 20 秒看护：解锁锁屏、压制中兴桌面，其他 App 不打扰
n=0
while [ $n -lt 40 ]; do
    f=$(dumpsys window 2>/dev/null | grep -m1 mCurrentFocus)
    if [ "$f" != "$prev" ]; then
        echo "focus $(date) uptime=$(cut -d' ' -f1 /proc/uptime) $f" >> "$LOG"
        prev="$f"
    fi
    case "$f" in
        *$DASH*) ;;
        *NotificationShade*|*Keyguard*)
            wm dismiss-keyguard >/dev/null 2>&1
            am start -n $DASH/.MainActivity >/dev/null 2>&1
            ;;
        *$ZTE*)
            echo "zte stole focus $(date) uptime=$(cut -d' ' -f1 /proc/uptime)" >> "$LOG"
            am force-stop $ZTE >/dev/null 2>&1
            am start -n $DASH/.MainActivity >/dev/null 2>&1
            ;;
        *)
            ;;
    esac
    n=$((n + 1))
    sleep 0.3
done

# 5) 之后 60 秒看护：中兴框架若改回默认桌面或抢到前台，立即纠正
n=0
while [ $n -lt 60 ]; do
    cur=$(settings get secure default_home 2>/dev/null)
    if [ "$cur" != "$DASH" ]; then
        echo "default_home reset to $cur $(date)" >> "$LOG"
        settings put secure default_home $DASH
        cmd package set-home-activity $DASH/.MainActivity
        am start -n $DASH/.MainActivity >/dev/null 2>&1
    else
        f=$(dumpsys window 2>/dev/null | grep -m1 mCurrentFocus)
        case "$f" in
            *$ZTE*)
                echo "focus stolen $(date) $f" >> "$LOG"
                am start -n $DASH/.MainActivity >/dev/null 2>&1
                ;;
        esac
    fi
    n=$((n + 1))
    sleep 1
done

echo "done $(date) uptime=$(cut -d' ' -f1 /proc/uptime)" >> "$LOG"

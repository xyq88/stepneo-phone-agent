#!/bin/sh
# StepX Neo 壁纸工具（绕过系统"壁纸来源"限制，任意自定义图片）
# 依赖: 手机 /data/local/tmp/stepneo-codex/wallpaper-tool.jar（app_process + shell 的 SET_WALLPAPER 权限）
#
# 用法:
#   ./wallpaper.sh info                     # 查看当前壁纸状态
#   ./wallpaper.sh set 本地图片.jpg home    # 只换桌面
#   ./wallpaper.sh set 本地图片.jpg lock    # 只换锁屏
#   ./wallpaper.sh set 本地图片.jpg both    # 桌面+锁屏
#   ./wallpaper.sh get 本地输出.png         # 导出当前桌面壁纸原图
#
# 回滚: 换之前先 get 备份；被主题引擎托管的壁纸备份不了，去 主题App 重选主题即可。
set -e
ADB=/opt/homebrew/bin/adb
JAR=/data/local/tmp/stepneo-codex/wallpaper-tool.jar
run() { $ADB shell "CLASSPATH=$JAR app_process / WallpaperTool $*"; }

case "${1:-}" in
  info) run info ;;
  live) run live ;;
  get)
    [ -n "$2" ] || { echo "用法: $0 get 本地输出.png"; exit 1; }
    run get /data/local/tmp/stepneo-codex/wallpaper-out.png
    $ADB pull /data/local/tmp/stepneo-codex/wallpaper-out.png "$2"
    $ADB shell rm -f /data/local/tmp/stepneo-codex/wallpaper-out.png
    ;;
  set)
    [ -n "$2" ] || { echo "用法: $0 set 本地图片.jpg [home|lock|both]"; exit 1; }
    WHERE=${3:-home}
    REMOTE=/data/local/tmp/stepneo-codex/wallpaper-in.img
    case "$2" in
      /*|./*) SRC="$2" ;; * ) SRC="$2" ;;
    esac
    $ADB push "$SRC" $REMOTE >/dev/null
    run set $REMOTE $WHERE
    $ADB shell rm -f $REMOTE
    ;;
  *) echo "用法: $0 info | live | get <本地.png> | set <本地图片> [home|lock|both]"; exit 1 ;;
esac

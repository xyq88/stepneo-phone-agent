#!/system/bin/sh
# StepOS 背屏控制：直接调 IStepOSDisplayManager，不需要点 UI
# 用法: backscreen.sh get | text <内容> | type text|time | state <name> [event] | framefile <点阵文件> | on | off
ROOT=/data/local/tmp/stepneo-codex
exec env CLASSPATH="$ROOT/backscreen-tool.jar" app_process / BackScreenTool "$@"

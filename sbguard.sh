#!/system/bin/sh
# ColorOS split screen detector.
# On ColorOS a split screen = several simultaneously visible standard tasks
# (each root task occupies half of the display, windowingMode stays "fullscreen").
while true; do
  n=$(dumpsys activity activities 2>/dev/null | grep -cE '^  \* Task\{.*type=standard.*visible=true visibleRequested=true')
  if [ "$n" -ge 2 ]; then v=1; else v=0; fi
  cur=$(settings get global sb_hide_status 2>/dev/null)
  if [ "$cur" != "$v" ]; then
    settings put global sb_hide_status "$v"
    log -t SBGUARD "visible_std_tasks=$n -> sb_hide_status=$v"
  fi
  sleep 2
done

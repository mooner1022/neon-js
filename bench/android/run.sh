#!/system/bin/sh
# Runs on the device (adb shell sh /data/local/tmp/bench/run.sh ROUNDS), after the setup in bench/android/README.md:
# compare.js on NeonJS (compiled and adaptive, both without the optimizing tier, and adaptive with it, the default) and on
# compiled Rhino 1.7 at full size,
# and compare-q.js (a quarter of the size) on the interpreters, round after round. Results in
# /data/local/tmp/bench/out/ROUND/CONFIG.txt, with a core's clock and the battery temperature before and after each.
#   CORES  taskset mask for every run (e.g. c0 for a phone's prime cores); unset runs unpinned
#   CPU    the core whose clock is logged (default 0)
#   ONLY   the configurations to run, by name (e.g. "neonjs-adaptive neonjs-compiled"); unset runs all
#   COOL   a battery temperature in tenths of a degree (e.g. 360): each run waits until the battery is no warmer
#   HOT    a battery temperature in tenths of a degree (e.g. 420): a run that ends with the battery warmer is the
#          last one (out/STOPPED says so, and there is no out/DONE)
cd /data/local/tmp
ROUNDS=${1:-3}
CPU=${CPU:-0}
# (the line of its own: some devices print a log of battery events too, each with a temperature)
temp() { dumpsys battery | sed -n 's/^ *temperature: *\([0-9][0-9]*\).*/\1/p' | head -n 1; }
state() {
  freq=/sys/devices/system/cpu/cpu$CPU/cpufreq
  echo "$1 clock $(cat $freq/scaling_cur_freq 2>/dev/null)/$(cat $freq/scaling_max_freq 2>/dev/null) battery $(temp)"
}
run() {
  name=$1; jar=$2; file=$3; shift 3
  case " ${ONLY:-$name} " in *" $name "*) ;; *) return ;; esac
  f=bench/out/$r/$name.txt
  if [ -n "${COOL:-}" ]; then while [ "$(temp)" -gt "$COOL" ]; do sleep 20; done; fi
  state start > $f
  s=$(date +%s)
  CLASSPATH=/data/local/tmp/$jar.jar ${CORES:+taskset $CORES} app_process "$@" bench/$file >> $f 2>&1
  echo "exit $? wall $(( $(date +%s) - s ))" >> $f
  state end >> $f
  if [ -n "${HOT:-}" ] && [ "$(temp)" -gt "$HOT" ]; then
    echo "after $name of round $r: battery $(temp)" > bench/out/STOPPED
    exit 1
  fi
}
NEON="/data/local/tmp dev.mooner.neonjs.cli.MainKt"
mkdir -p rhino-cache
for r in $(seq 1 $ROUNDS); do
  mkdir -p bench/out/$r
  run neonjs-adaptive neonjs-cli compare.js -Dneonjs.jit.tier2=false $NEON --adaptive
  run rhino17-compiled rhino17-bench compare.js /data/local/tmp RhinoBench compiled
  run neonjs-compiled neonjs-cli compare.js -Dneonjs.jit.tier2=false $NEON --compiled
  run neonjs-adaptive-t2 neonjs-cli compare.js $NEON --adaptive
  run neonjs-interpreter neonjs-cli compare-q.js $NEON --interpreter
  run rhino19-interpreted rhino19-bench compare-q.js /data/local/tmp RhinoBench interpreted
  run rhino17-interpreted rhino17-bench compare-q.js /data/local/tmp RhinoBench interpreted
done
echo done > bench/out/DONE

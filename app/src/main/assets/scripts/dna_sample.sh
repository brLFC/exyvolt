# Silicon DNA sampler (runs inside a single su call per measurement segment).
#
# Reads, for the requested duration, the fuel-gauge coulomb counter (QH:QL registers 0x4d/0x4e in
# fg_data), cell voltage (0x09), battery driver current, and GPU clock.
# Shell builtins only inside the loop: spawning external processes per read would delay samples and
# add CPU load right during an energy measurement.
#
# Android's mksh uses 32-bit integer math: time is tracked in microseconds from segment start
# (fits up to ~35 min), never absolute nanoseconds.
#
# Output: "B <temp>", "CB <proc_stat_cpu>", repeated "S <t0_us> <t1_us> [reg:val...] c:<raw> [v:<uV>] f:<kHz>", "CE <proc_stat_cpu>", "E <temp>".
FG='@FG@'
B='@BAT@'
G='@GPUFREQ@'
T='@TEMP@'
DUR=@DUR_US@
t=
[ -n "$T" ] && read -r t 2>/dev/null < "$T"
echo "B $t"
cb=
read -r cb 2>/dev/null < /proc/stat
[ -n "$cb" ] && echo "CB $cb"
e=$EPOCHREALTIME
s0=${e%.*}
u0=$((10#${e#*.}))
while :; do
  e=$EPOCHREALTIME
  t0=$(( (${e%.*} - s0) * 1000000 + 10#${e#*.} - u0 ))
  [ "$t0" -ge "$DUR" ] && break
  v=
  if [ -n "$FG" ]; then
    while IFS= read -r l; do
      case "$l" in
        0x09:*|0x4d:*|0x4e:*|0x4D:*|0x4E:*) set -- $l; v="$v $1$2" ;;
      esac
    done < "$FG"
  fi
  c=
  u=
  f=
  read -r c 2>/dev/null < "$B/current_now"
  [ -z "$FG" ] && read -r u 2>/dev/null < "$B/voltage_now"
  read -r f 2>/dev/null < "$G"
  e=$EPOCHREALTIME
  t1=$(( (${e%.*} - s0) * 1000000 + 10#${e#*.} - u0 ))
  echo "S $t0 $t1$v c:$c${u:+ v:$u} f:$f"
  [ -z "$FG" ] && sleep 0.1
done
ce=
read -r ce 2>/dev/null < /proc/stat
[ -n "$ce" ] && echo "CE $ce"
t=
[ -n "$T" ] && read -r t 2>/dev/null < "$T"
echo "E $t"

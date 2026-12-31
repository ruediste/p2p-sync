#!/bin/bash
# Runs all measurements on the computer: downloads the photos and data sets, builds the encoders and metrics, measures, and
# writes work/results-TARGET.md, the diagrams and work/results.tar.gz. Can be interrupted and started again, as completed
# steps are kept. To measure again from the beginning, delete work/search*, work/grid, work/experiments* and work/*-scores.csv.
#
#   PHOTOS=100 ./run.sh   only uses the first 100 photos of a random order. Later, more can be added with a higher number
#   TARGET=85 ./run.sh    uses another target than 90. The results are kept apart
#   METRICS=0 ./run.sh    does not compare the metrics with the ratings of people, which requires a download of 2.6 GB
#   PROCESSES=8 ./run.sh  limits the number of processes. Otherwise, it depends on the cores and the free memory
#   COMMONS=1 ./run.sh    also uses the photos of Wikimedia Commons, which limits the number of files
set -eo pipefail
cd "$(dirname "$0")"
step() { echo "== $(date +%H:%M) $*"; }
for tool in python3 curl unzip gcc g++ cmake ninja nasm; do
    command -v $tool >/dev/null || { echo "$tool is missing. On Debian or Ubuntu: sudo apt install python3-venv curl unzip build-essential cmake ninja-build nasm"; exit 1; }
done
mkdir -p work/photos work/data
python=work/venv/bin/python

step "Python packages"
[ -x $python ] || python3 -m venv work/venv
$python -m pip install -q -r requirements.txt
step "Metrics and encoders"
[ -f work/lib/libmetrics_exact.so ] || native/build.sh
[ -f work/lib/libphotoencoders.so ] || native/build_encoders.sh linux
step "Photos"
$python download.py
if [ ! -f work/photos/S001.png ]; then
    [ -x /opt/pw-browsers/chromium ] || $python -m playwright install chromium
    $python download.py H003 H010
    $python screenshots.py
fi
step "Search: each photo with each format"
$python measure.py search
step "Grid: crops with different resolutions and qualities"
$python measure.py grid
step "Experiments"
$python experiments.py
if [ "$METRICS" != 0 ]; then
    step "Comparison of the metrics"
    $python check_metrics.py download
    [ -f work/cid22-scores.csv ] || $python check_metrics.py scores
    { $python check_metrics.py evaluate; $python check_metrics.py jnd; } >work/metrics.md
fi
step "Evaluation"
$python evaluate.py | tee work/results-${TARGET:-90}.md
tar czf work/results.tar.gz -C work --exclude='*.tmp' $(cd work && ls -d search* grid experiments* *-scores.csv *.md 2>/dev/null)
step "Completed, see work/results-${TARGET:-90}.md"

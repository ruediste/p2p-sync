#!/bin/bash
# Runs all measurements on the computer: downloads the photos and data sets, builds the encoders and metrics, measures, and
# writes work/results.md and the diagrams. Takes some hours. Can be interrupted and started again, as completed steps
# are kept. To measure again from the beginning, delete work/search, work/grid, work/experiments and work/*-scores.csv.
#
#   COMMONS=1 ./run.sh    also downloads the photos of Wikimedia Commons, which limits the number of files
set -e
cd "$(dirname "$0")"
mkdir -p work
[ -d work/venv ] || python3 -m venv work/venv
python=work/venv/bin/python
$python -m pip install -q -r requirements.txt
[ -f work/lib/libmetrics_exact.so ] || native/build.sh
[ -f work/lib/libphotoencoders.so ] || native/build_encoders.sh linux
[ -x /opt/pw-browsers/chromium ] || $python -m playwright install chromium

$python download.py FloreView VISION HDR+ FiveK ${COMMONS:+Commons}
[ -f work/photos/S001.png ] || $python screenshots.py
$python check_metrics.py download

[ -f work/cid22-scores.csv ] || $python check_metrics.py scores
$python measure.py search
$python measure.py grid
$python experiments.py
{
    $python check_metrics.py evaluate
    $python check_metrics.py jnd
    $python evaluate.py
} | tee work/results.md

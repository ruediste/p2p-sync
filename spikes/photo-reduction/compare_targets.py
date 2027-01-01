"""Compares the sizes of the same photos for different targets, using the results of "measure.py search".

usage: compare_targets.py [target...]

Only uses photos which were searched for all targets. Camera RAW is omitted, as it is always much larger.
"""
import sys

import numpy as np

from evaluate import NAMES, final, infos, percent, read, relative, table

TARGETS = [float(t) for t in sys.argv[1:]] or [45, 60, 77, 85, 90]
CODECS = ('jpeg420', 'jpegli420', 'jpegli444', 'mozjpeg420', 'mozjpeg444', 'webp', 'avif420')


def main():
    results = {t: read('search' if t == 90 else f'search-{t:g}') for t in TARGETS}
    ids = [i for i in results[TARGETS[0]] if infos[i]['kind'] != 'camera RAW' and all(results[t].get(i, {}).get('codecs') for t in TARGETS)]
    header = ['format'] + [f'target {t:g}' for t in TARGETS]
    print(f'## Targets compared, using the same {len(ids)} photos')

    def rows(value):
        return [[NAMES[c]] + [value(c, t) for t in TARGETS] for c in CODECS]

    def reached(codec):
        """The photos for which the size is known for all targets"""
        return [i for i in ids if all(final(results[t][i], codec)[1] for t in TARGETS)]

    print('Size of the reduced photo compared to the original, median of the photos reaching all targets')
    table(header + ['photos'], [row + [len(reached(c))] for c, row in zip(CODECS, rows(
        lambda c, t: percent(np.median([final(results[t][i], c)[0] / results[t][i]['bytes'] for i in reached(c)] or [np.nan]))))])
    print(f'Size compared to the target {TARGETS[-1]:g}, median of the same photos')
    table(header, rows(lambda c, t: percent(np.median([final(results[t][i], c)[0] / final(results[TARGETS[-1]][i], c)[0] for i in reached(c)] or [np.nan]))))
    print('Bits per pixel, median of the same photos')
    table(header, rows(lambda c, t: f"{np.median([final(results[t][i], c)[0] * 8 / results[t][i]['width'] / results[t][i]['height'] for i in reached(c)] or [np.nan]):.2f}"))
    print('Space saved in all files together, if photos saving less than 20% are kept. In brackets the part of the photos which are reduced')

    def saved(codec, target):
        group = [results[target][i] for i in ids]
        kept = [relative(r, codec) for r in group]
        total = 1 - sum(k * r['bytes'] for k, r in zip(kept, group)) / sum(r['bytes'] for r in group)
        return f'{percent(total)} ({percent(np.mean([k < 1 for k in kept]))})'
    table(header, rows(saved))
    print('Quality setting, median')
    table(header, rows(lambda c, t: f"{np.median([results[t][i]['codecs'][c]['steps'][-1]['quality'] for i in ids if c in results[t][i]['codecs']]):.0f}"))


if __name__ == '__main__':
    main()

"""Prints the tables of the report as Markdown, and creates its diagrams in the directory "diagrams"."""
import csv
import json
from collections import defaultdict

import matplotlib
import numpy as np

matplotlib.use('Agg')
import matplotlib.pyplot as plt

from download import path_of, photos
from encoders import HERE, WORK
from measure import EXPERIMENTS, FACTORS, RELAXED_CODECS, SCALED_CODECS, SEARCH, SEARCH_CODECS, TARGET

# "clearly visible" according to the other metrics, and worth a closer look
VISIBLE, CLOSER = dict(cvvdp=9.6, butteraugli3=1.4), dict(cvvdp=9.7, butteraugli3=1.0)
MINIMAL_SAVING = .2
NAMES = dict(jpeg420='JPEG libjpeg-turbo 4:2:0', jpeg444='JPEG libjpeg-turbo 4:4:4', jpegli420='JPEG jpegli 4:2:0', jpegli444='JPEG jpegli 4:4:4',
             mozjpeg420='JPEG mozjpeg 4:2:0', mozjpeg444='JPEG mozjpeg 4:4:4', webp='WebP', avif420='AVIF 4:2:0', avif444='AVIF 4:4:4',
             jpegli='JPEG jpegli, the smaller one', original='unchanged')
COLORS = dict(jpeg420='#257de0', jpegli='#f47230', jpegli420='#f47230', mozjpeg420='#c2255c', webp='#00b894', avif420='#6a4ce2')
KINDS = ['phone', 'phone 48+ MP', 'phone low light', 'older phone', 'phone HEIC', 'messenger', 'camera', 'camera RAW']
infos = {p['id']: p for p in photos()}


def read(directory):
    return {p.stem: json.loads(p.read_text()) for p in sorted((WORK / directory).glob('*.json'))}


def table(header, rows):
    print('\n| ' + ' | '.join(header) + ' |\n|' + '---|' * len(header))
    for row in rows:
        print('| ' + ' | '.join(str(c) for c in row) + ' |')
    print()


def searched(results):
    """4:4:4 was only searched for a part of the photos, as Android does not guarantee to decode it"""
    return [c for c in SEARCH_CODECS + ('avif444',) if any(c in r['codecs'] for r in results.values())]


def percent(value):
    return f'{value * 100:.0f}%'


def kind_of(id, result):
    kind = infos[id]['kind']
    return 'phone 48+ MP' if kind == 'phone' and result['width'] * result['height'] > 45e6 else kind


def final(result, codec):
    """Size and whether the target is reached. "jpegli" is the smaller one of both kinds of subsampling"""
    if codec == 'jpegli':
        return min((final(result, c) for c in ('jpegli420', 'jpegli444')), key=lambda f: (not f[1], f[0]))
    entry = result['codecs'].get(codec)
    return (entry['steps'][-1]['bytes'], entry['reached']) if entry else (np.inf, False)


def relative(result, codec):
    """The size of the file which is kept, relative to the original"""
    size, reached = final(result, codec)
    size /= result['bytes']
    return size if reached and size <= 1 - MINIMAL_SAVING else 1


def savings(results):
    print('## Savings')
    codecs = ('jpeg420', 'jpegli420', 'jpegli', 'mozjpeg420', 'mozjpeg444', 'webp', 'avif420')
    groups = defaultdict(list)
    for id, result in results.items():
        groups[kind_of(id, result)].append(result)
    rows = []
    kinds = [k for k in KINDS if k in groups and k != 'camera RAW'] + [k for k in groups if k not in KINDS]
    for kind in kinds + ['all of them']:
        group = groups[kind] if kind in groups else [r for k in kinds for r in groups[k]]
        size = np.median([r['bytes'] / r['width'] / r['height'] * 8 for r in group])
        row = [kind, len(group), f'{size:.1f}']
        for codec in codecs:
            values = [relative(r, codec) for r in group]
            total = 1 - sum(v * r['bytes'] for v, r in zip(values, group)) / sum(r['bytes'] for r in group)
            row.append(f'{percent(total)} ({percent(np.mean([v < 1 for v in values]))})')
        rows.append(row)
    print('Saved space for the sum of the files, and in brackets the part of the photos which are reduced')
    table(['kind', 'photos', 'bits per pixel'] + [NAMES[c] for c in codecs], rows)

    print('Size compared to the best JPEG of jpegli for the same photo, if both reach the target')
    rows = []
    for codec in searched(results):
        pairs = [(final(r, codec), final(r, 'jpegli')) for r in results.values() if codec in r['codecs']]
        ratios = [a[0] / b[0] for a, b in pairs if a[1] and b[1]]
        if not ratios:
            continue
        rows.append([NAMES[codec], percent(np.median(ratios)), f'{percent(np.percentile(ratios, 10))} – {percent(np.percentile(ratios, 90))}',
                     percent(np.mean([a[1] for a, _ in pairs])), percent(np.mean([r < 1 for r in ratios]))])
    table(['format', 'median', '10 – 90% of the photos', 'target reached', 'smaller than the best JPEG'], rows)

    qualities = [(c, [r['codecs'][c]['steps'][-1]['quality'] for r in results.values() if c in r['codecs'] and r['codecs'][c]['reached']]) for c in searched(results)]
    qualities = [(c, q) for c, q in qualities if q]
    print('Quality settings used')
    table(['format', 'lowest', '5%', 'median', '95%', 'highest'], [[NAMES[c]] + [round(v) for v in np.percentile(q, (0, 5, 50, 95, 100))] for c, q in qualities])


def worth(results):
    print('## When it is not worth trying')
    rows = []
    for low, high in ((0, 1), (1, 1.5), (1.5, 2), (2, 3), (3, 4), (4, 6), (6, 99)):
        group = [r for id, r in results.items() if infos[id]['kind'] not in ('camera RAW', 'phone HEIC') and low <= r['bytes'] * 8 / r['width'] / r['height'] < high]
        if group:
            rows.append([f'{low} – {high}' if high < 99 else f'over {low}', len(group)] + [percent(np.mean([relative(r, c) < 1 for r in group])) for c in ('jpegli', 'avif420')])
    table(['bits per pixel of the JPEG', 'photos', 'reduced as JPEG', 'reduced as AVIF'], rows)


def tile_choice(results):
    print('## Tiles')
    rows = []
    for codec in searched(results):
        entries = [r['codecs'][codec] for r in results.values() if codec in r['codecs'] and r['tile_count'] > 16 and r['codecs'][codec]['reached']]
        if not entries:
            continue
        increase = np.array([e['steps'][-1]['quality'] - e['searched'] for e in entries])
        first = [min(e['steps'][0]['tiles']) for e in entries]
        rows.append([NAMES[codec], percent(np.mean(increase > 0)), max(increase), f'{np.median(first):.1f}', f'{min(first):.1f}',
                     f'{np.mean([len(e["steps"]) for e in entries]):.1f}'])
    print('Quality found with 16 tiles, then verified with all')
    table(['format', 'increase necessary', 'largest increase', 'median score of the worst tile', 'lowest', 'encodings of the whole photo'], rows)
    rows = []
    for codec in RELAXED_CODECS:
        entries = [e for r in results.values() if (e := r['codecs'].get(codec)) and e.get('relaxed') and e['reached']]
        entries = [e for e in entries if TARGET - 1 < np.percentile(e['relaxed']['tiles'], 10) < TARGET + 1.5]
        if not entries:
            continue
        rows.append([NAMES[codec], len(entries), percent(np.median([e['relaxed']['bytes'] / e['steps'][-1]['bytes'] for e in entries])),
                     f'{np.median([min(e["relaxed"]["tiles"]) for e in entries]):.1f}', f'{min(min(e["relaxed"]["tiles"]) for e in entries):.1f}'])
    print('If a tenth of the tiles was allowed to miss the target')
    table(['format', 'photos', 'size compared to the worst tile', 'worst tile, median', 'worst tile, lowest'], rows)


def disagreement(results):
    print('## Other metrics, for the worst and a median tile of each photo')
    rows, examples = [], []
    for codec in searched(results):
        checks = [(id, o) for id, r in results.items() if codec in r['codecs'] and r['codecs'][codec]['reached'] for o in r['codecs'][codec]['others']]
        if not checks:
            continue
        cvvdp, butteraugli = np.array([o['cvvdp'] for _, o in checks]), np.array([o['butteraugli3'] for _, o in checks])
        rows.append([NAMES[codec], len(checks), f'{np.median(cvvdp):.2f}', f'{cvvdp.min():.2f}', (cvvdp < CLOSER['cvvdp']).sum(), (cvvdp < VISIBLE['cvvdp']).sum(),
                     f'{np.median(butteraugli):.2f}', f'{butteraugli.max():.2f}', (butteraugli > CLOSER['butteraugli3']).sum(), (butteraugli > VISIBLE['butteraugli3']).sum()])
        examples += [(o['cvvdp'], o['butteraugli3'], o['ssimulacra2'], id, codec, o['tile'], r) for id, o in checks
                     if o['cvvdp'] < CLOSER['cvvdp'] or o['butteraugli3'] > CLOSER['butteraugli3'] for r in [results[id]]]
    table(['format', 'tiles', 'CVVDP median', 'lowest', '< 9.7', '< 9.6', 'Butteraugli median', 'highest', '> 1.0', '> 1.4'], rows)
    chosen = {e[3:6]: e for part in (sorted(examples, key=lambda e: e[0])[:8], sorted(examples, key=lambda e: -e[1])[:8]) for e in part}
    table(['photo', 'kind', 'format', 'tile', 'SSIMULACRA 2', 'CVVDP', 'Butteraugli'],
          [[e[3], infos[e[3]]['kind'], NAMES[e[4]], e[5], f'{e[2]:.1f}', f'{e[0]:.2f}', f'{e[1]:.2f}'] for e in chosen.values()])


def times(results):
    print('## Time in the measurements: seconds of one core per photo, median')
    group = [r for r in results.values() if 10e6 < r['width'] * r['height'] < 14e6]
    table(['format', 'search', 'verification'], [[NAMES[c]] + [f"{np.median([r['codecs'][c]['times'][s] for r in group if c in r['codecs']]):.0f}" for s in ('search', 'verify')]
                                                 for c in searched(results)])


def curve(rows, codec, factor=1):
    """Scores of the worst tile, and bits per pixel of the original resolution"""
    part = sorted((r for r in rows if r['codec'] == codec and r['factor'] == factor), key=lambda r: r['quality'])
    return np.maximum.accumulate([min(r['tiles']) for r in part]), np.array([r['bytes'] for r in part])


def size_at(rows, codec, target=TARGET, factor=1):
    scores, sizes = curve(rows, codec, factor)
    if not scores[0] <= target <= scores[-1]:
        return np.nan
    return float(np.exp(np.interp(target, scores, np.log(sizes))))


def grid_tables(grid):
    results = {id: g['results'] for id, g in grid.items() if 'results' in g}
    print(f'## Grid: crops of {len(results)} photos')
    print('Size at a score, compared to jpegli 4:4:4, median')
    codecs = [c for c in NAMES if c not in ('jpegli', 'original')]
    rows = []
    for codec in codecs:
        row = [NAMES[codec]]
        for target in (70, 80, 85, 90):
            ratios = [size_at(r, codec, target) / size_at(r, 'jpegli444', target) for r in results.values()]
            row.append(percent(np.nanmedian(ratios)) if np.isfinite(ratios).sum() > len(ratios) / 3 else '–')
        rows.append(row + [percent(np.mean([curve(r, codec)[0][-1] >= TARGET for r in results.values()]))])
    table(['format', 'score 70', '80', '85', '90', f'{TARGET} is possible'], rows)

    print('Size at a score of 90 compared to 85')
    ratios = {c: np.array([size_at(r, c, 90) / size_at(r, c) for r in results.values()]) for c in codecs}
    table(['format', 'photos', 'median'], [[NAMES[c], np.isfinite(v).sum(), percent(np.nanmedian(v))] for c, v in ratios.items() if np.isfinite(v).any()])

    print(f'Butteraugli 3-norm of the worst tile at a score of {TARGET}, median')
    rows = []
    for codec in codecs:
        values = []
        for r in results.values():
            part = sorted((x for x in r if x['codec'] == codec and x['factor'] == 1), key=lambda x: x['quality'])
            values.append(np.interp(TARGET, np.maximum.accumulate([min(x['tiles']) for x in part]), [max(x['butteraugli3']) for x in part]))
        rows.append([NAMES[codec], f'{np.median(values):.2f}', f'{max(values):.2f}'])
    table(['format', 'median', 'highest'], rows)

    print('Scaling without compression, enlarged with different filters: score of the worst tile, median, and photos with at least 90')
    rows = []
    for factor in FACTORS:
        row = [percent(factor)]
        for filter in ('bilinear', 'bicubic', 'lanczos'):
            values = [min(x['tiles']) for r in results.values() for x in r if x['codec'] == 'none' and x['factor'] == factor and x['filter'] == filter]
            row.append(f'{np.median(values):.0f} ({percent(np.mean(np.array(values) >= 90))})')
        rows.append(row)
    table(['resolution', 'bilinear', 'bicubic', 'Lanczos'], rows)

    print(f'Size at a score of {TARGET} for a lower resolution, compared to the full one')
    rows = []
    for codec in SCALED_CODECS:
        for factor in FACTORS:
            ratios = np.array([size_at(r, codec, factor=factor) / size_at(r, codec) for r in results.values()])
            possible = np.isfinite([size_at(r, codec, factor=factor) for r in results.values()])
            valid = ratios[np.isfinite(ratios)]
            rows.append([NAMES[codec], percent(factor), percent(possible.mean()), percent(np.median(valid)) if len(valid) else '–',
                         percent(np.mean(np.nan_to_num(ratios, nan=9) < .95))])
    table(['format', 'resolution', 'target possible', 'size, median of these', 'photos saving over 5%'], rows)
    return results


def experiments(data):
    data = list(data.values())
    crops, screenshots = [d for d in data if 'encoder' in d], [d['screenshot'] for d in data if 'screenshot' in d]
    if crops:
        print(f'## Experiments with {len(crops)} crops\nRepeated: score compared to the original, size compared to the first result, lowest CVVDP, highest Butteraugli')
        rows = []
        for codec in crops[0]['repeated']:
            for i in range(4):
                steps = [d['repeated'][codec] for d in crops]
                rows.append([NAMES[codec], i + 1, f'{np.median([s[i]["original"] for s in steps]):.1f}', f'{min(s[i]["original"] for s in steps):.1f}',
                             percent(np.median([s[i]['bytes'] / s[0]['bytes'] for s in steps])), f'{min(s[i]["others"]["cvvdp"] for s in steps):.2f}',
                             f'{max(s[i]["others"]["butteraugli3"] for s in steps):.2f}'])
        table(['format', 'times', 'score, median', 'lowest', 'size', 'CVVDP', 'Butteraugli'], rows)
        print('Encoders at the target: size compared to jpegli 4:2:0, and median and worst of the other metrics')
        rows = []
        for codec in crops[0]['encoder']:
            entries = [d['encoder'][codec] for d in crops]
            ratios = [e['exact'] / d['encoder']['jpegli420']['exact'] for e, d in zip(entries, crops) if e['score'] >= TARGET <= d['encoder']['jpegli420']['score']]
            cvvdp, butteraugli = [e['others']['cvvdp'] for e in entries], [e['others']['butteraugli3'] for e in entries]
            rows.append([NAMES[codec], percent(np.median(ratios)), f'{np.median(cvvdp):.2f} ({min(cvvdp):.2f})', f'{np.median(butteraugli):.2f} ({max(butteraugli):.2f})'])
        table(['format', 'size', 'CVVDP', 'Butteraugli'], rows)
        print('Enlarged to twice the size')
        rows = []
        for key in crops[0]['enlarged']:
            entries = [d['enlarged'][key] for d in crops]
            rows.append([key] + [f'{np.median(v):.2f} ({f(v):.2f})' for v, f in (
                ([e['normal']['ssimulacra2'] for e in entries], min), ([e['enlarged']['ssimulacra2'] for e in entries], min),
                ([e['normal']['cvvdp'] for e in entries], min), ([e['cvvdp'] for e in entries], min),
                ([e['normal']['butteraugli3'] for e in entries], max), ([e['enlarged']['butteraugli3'] for e in entries], max))])
        table(['format and target', 'SSIMULACRA 2', 'enlarged', 'CVVDP', 'enlarged', 'Butteraugli', 'enlarged'], rows)
        print('Noise added: size at the target, median compared to no noise')
        table(['format', '2', '4', '8'], [[NAMES[c]] + [percent(np.median([d['noise'][f'added {s}'][c] / d['noise']['added 0'][c] for d in crops])) for s in (2, 4, 8)]
                                          for c in ('mozjpeg420', 'avif420')])
        print('Slightly blurred: score, median', {k: round(float(np.median([d['noise'][k] for d in crops])), 1) for k in crops[0]['noise'] if k.startswith('removed')})
        print('\nEnlarged photos: score of the scaling alone, and size compared to full resolution')
        rows = []
        for key in crops[0]['zoom']:
            base = key.split()[0] + ' 1'
            row = [key, f'{np.median([d["zoom"][key]["limit"] for d in crops]):.1f}']
            for c in ('mozjpeg420', 'avif420'):
                ratios = [d['zoom'][key][c]['exact'] / d['zoom'][base][c]['exact'] for d in crops if d['zoom'][key][c] and d['zoom'][base][c]]
                row.append(f'{percent(np.median(ratios))} ({len(ratios)})' if ratios else '–')
            rows.append(row)
        table(['photo and resolution', 'score', NAMES['mozjpeg420'], NAMES['avif420']], rows)
        print('Speed of libaom: size compared to 6, and time')
        table(['speed', 'size', 'seconds per megapixel'], [[s, percent(np.median([d['speed'][s]['exact'] / d['speed']['6']['exact'] for d in crops])),
              f'{np.median([d["speed"][s]["seconds"] for d in crops]) / 1.048576:.2f}'] for s in crops[0]['speed']])
    if screenshots:
        print('Screenshots: size compared to PNG')
        table(['format', 'median', 'range', 'target reached'], [
            [name, percent(np.median(v)), f'{percent(min(v))} – {percent(max(v))}', percent(np.mean(reached))]
            for name in screenshots[0] if name != 'png'
            for v, reached in [([(s[name]['bytes'] if isinstance(s[name], dict) else s[name]) / s['png'] for s in screenshots],
                                [not isinstance(s[name], dict) or s[name]['score'] >= TARGET for s in screenshots])]])


def style(axes, title, x, y):
    axes.set_title(title, loc='left', fontsize=11, color='#191919')
    axes.set_xlabel(x, color='#666666')
    axes.set_ylabel(y, color='#666666')
    axes.tick_params(colors='#666666', length=0)
    axes.grid(color='#e7e7e7', linewidth=.7)
    axes.set_axisbelow(True)
    for side in axes.spines:
        axes.spines[side].set_visible(side == 'bottom')
        axes.spines[side].set_color('#c2c2c2')


def diagram_scores(results):
    """The geometric mean of the size over all crops for each score"""
    figure, axes = plt.subplots(figsize=(8, 4.6), dpi=150)
    scores = np.arange(65, 91.1, .5)
    codecs = ('jpeg420', 'jpegli420', 'mozjpeg420', 'webp', 'avif420')
    for codec in codecs:
        sizes = np.array([[size_at(r, codec, s) for s in scores] for r in results.values()]) * 8 / 1024 ** 2
        others = np.array([[size_at(r, c, s) for s in scores] for r in results.values() for c in codecs]).reshape(len(results), len(codecs), -1)
        common = np.isfinite(others).all(axis=1)  # the same photos for all formats
        values = np.array([np.exp(np.log(sizes[common[:, i], i]).mean()) if common[:, i].sum() >= len(results) / 2 else np.nan for i in range(len(scores))])
        axes.plot(scores, values, color=COLORS[codec], linewidth=2, label=NAMES[codec])
    axes.axvline(TARGET, color='#666666', linewidth=1, linestyle=(0, (4, 3)))
    axes.annotate('target', (TARGET, axes.get_ylim()[1]), xytext=(-4, -4), textcoords='offset points', ha='right', va='top', color='#666666')
    axes.set_ylim(bottom=0)
    axes.legend(frameon=False, labelcolor='#191919', loc='upper left')
    style(axes, 'File size and score of the worst tile', 'SSIMULACRA 2', 'bits per pixel, geometric mean')
    figure.tight_layout()
    figure.savefig(HERE / 'diagrams' / 'size-score.png')


def diagram_savings(results):
    """For each format: the photos ordered by the size of the result"""
    figure, axes = plt.subplots(figsize=(8, 4.6), dpi=150)
    group = [r for id, r in results.items() if infos[id]['kind'] not in ('camera RAW', 'phone HEIC', 'messenger')]
    for codec in ('jpeg420', 'jpegli', 'mozjpeg420', 'webp', 'avif420'):
        sizes = sorted(final(r, codec)[0] / r['bytes'] if final(r, codec)[1] else 9 for r in group)
        axes.plot(np.linspace(0, 100, len(sizes)), np.array(sizes) * 100, color=COLORS[codec], linewidth=2, label=NAMES[codec])
    axes.axhline(80, color='#666666', linewidth=1, linestyle=(0, (4, 3)))
    axes.annotate('above: the original is kept', (0, 80), xytext=(4, 4), textcoords='offset points', color='#666666')
    axes.set_ylim(0, 160)
    axes.legend(frameon=False, labelcolor='#191919', loc='lower right')
    style(axes, f'Size of the result for {len(group)} JPEG photos of phones and cameras', '% of the photos, ordered for each format', '% of the original')
    figure.tight_layout()
    figure.savefig(HERE / 'diagrams' / 'savings.png')


def main():
    (HERE / 'diagrams').mkdir(exist_ok=True)
    all_results = read(SEARCH)
    results = {id: r for id, r in all_results.items() if r.get('codecs')}
    print(len(results), 'photos,', len(all_results) - len(results), 'too small or transparent')
    print({k: sum(kind_of(i, r) == k for i, r in results.items()) for k in KINDS})
    for part in (savings, worth, tile_choice, disagreement, times):
        part(results)
    diagram_savings(results)
    diagram_scores(grid_tables(read('grid')))
    experiments(read(EXPERIMENTS))


if __name__ == '__main__':
    main()

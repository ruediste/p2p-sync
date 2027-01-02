// The comparison of photos in photos.md. Nothing is stored or sent.
{
  const $ = id => document.getElementById(id);
  // the page contains the texts in its language, see compare.html
  const texts = JSON.parse($('compare-texts').textContent);
  const text = (key, values) => texts[key].replace(/{(\w+)}/g, (match, name) => values[name]);
  const percent = number => text('percent', {number});
  // width and height are those of the part which is shown, the sizes those of the whole files.
  // The target was a score of 85 for the smaller version, and 75 for the smallest one.
  // start is the place shown first
  const photos = [
    {id: 'f008', start: [.55, .6], width: 800, height: 800, original: 3701247, smaller: 1721135, smallest: 1048640},
    {id: 'h033', start: [.3, .5], width: 800, height: 800, original: 3003683, smaller: 1480731, smallest: 658027},
    {id: 'v018', start: [.65, .7], width: 800, height: 800, original: 159416, smaller: 79619, smallest: 37049},
    {id: 'f060', start: [.5, .4], width: 800, height: 800, original: 5378630, smaller: 1481337, smallest: 710814},
    {id: 'v055', start: [.3, .4], width: 800, height: 720, original: 159941, smaller: 94591, smallest: 45955},
    {id: 'f031', start: [.6, .5], width: 800, height: 800, original: 2617002, smaller: 963104, smallest: 411189}
  ];
  const choices = {
    version: {smaller: texts.smaller, smallest: texts.smallest},
    zoom: {1: percent(100), 2: percent(200), 4: percent(400)},
    view: {side: texts.side, swap: texts.swap},
    mode: {test: texts.test, labels: texts.labels}
  };
  /** For the photos and the answers, where the names are too long */
  const labels = {smaller: text('score', {score: 85}), smallest: text('score', {score: 75})};
  const directory = new URL('compare/', document.currentScript.src);
  const stage = $('stage'), panes = [...stage.children];
  const state = {photo: 0, version: 'smaller', zoom: '2', view: 'side', mode: 'test'};
  const scores = Object.fromEntries(Object.keys(choices.version).map(version => [version, {right: 0, wrong: 0, none: 0}]));
  let flipped, answer = null; // whether the original is the second one
  let [x, y] = photos[0].start; // center of the view, as part of the photo
  let loading = 0;

  const photo = () => photos[state.photo];
  const url = (photo, version) => new URL(`${photo.id}-${version}.webp`, directory).href;
  const megabytes = new Intl.NumberFormat(document.documentElement.lang, {minimumFractionDigits: 1, maximumFractionDigits: 1});
  const size = bytes => bytes < 1e6 ? Math.round(bytes / 1e3) + ' KB' : megabytes.format(bytes / 1e6) + ' MB';
  const guessing = () => state.mode === 'test' && !answer;
  const order = () => state.mode === 'test' && flipped ? [state.version, 'original'] : ['original', state.version];
  /** CSS pixels for each pixel of the photo */
  const scale = () => state.zoom / (devicePixelRatio || 1);

  function place() {
    const pane = panes.find(pane => pane.clientWidth);
    if (!pane) return;
    const dpr = devicePixelRatio || 1, width = photo().width * scale(), height = photo().height * scale();
    const limit = (center, size, room) => size <= room ? .5 : Math.min(1 - room / 2 / size, Math.max(room / 2 / size, center));
    x = limit(x, width, pane.clientWidth);
    y = limit(y, height, pane.clientHeight);
    const left = Math.round((pane.clientWidth / 2 - x * width) * dpr) / dpr;
    const top = Math.round((pane.clientHeight / 2 - y * height) * dpr) / dpr;
    for (const {style} of panes.map(pane => pane.querySelector('img')))
      Object.assign(style, {width: width + 'px', height: height + 'px', transform: `translate(${left}px,${top}px)`});
  }

  async function load() {
    const current = ++loading;
    await Promise.all(panes.map(async (pane, index) => {
      const image = pane.querySelector('img'), note = pane.querySelector('i'), source = url(photo(), order()[index]);
      if (image.src === source && !image.style.visibility) return;
      image.style.visibility = 'hidden';
      note.hidden = false;
      note.textContent = texts.loading;
      image.src = source;
      try {
        await image.decode();
      } catch {
        if (current === loading) note.textContent = texts.failed;
        return;
      }
      if (current !== loading) return;
      image.style.visibility = '';
      note.hidden = true;
    }));
  }

  function draw() {
    for (const id in choices)
      for (const button of $(id).children) button.setAttribute('aria-pressed', state[id] === button.dataset.key);
    stage.className = state.view;
    panes.forEach((pane, index) => {
      const letter = 'AB'[index], version = order()[index] === 'original' ? texts.original : labels[state.version];
      const label = guessing() ? letter : state.mode === 'test' ? `${letter}: ${version}` : version;
      pane.querySelector('b').textContent = label;
      pane.setAttribute('aria-label', `${texts.photos[photo().id]}, ${label}`);
    });
    const {id, original, [state.version]: reduced} = photo();
    const saved = text('saved', {original: size(original), reduced: size(reduced), percent: percent(Math.round(100 - 100 * reduced / original))});
    $('text').textContent = guessing() ? texts.question
      : answer ? [texts[answer], text('answer', {letter: flipped ? 'B' : 'A'}), saved].join(' ') : saved;
    const note = document.createElement('small');
    note.textContent = text('photo', {number: state.photo + 1, count: photos.length, name: texts.photos[id]})
      + (state.view === 'swap' ? '. ' + texts.tap : '');
    $('text').append(note);
    $('answers').hidden = !guessing();
    $('score').textContent = Object.entries(scores).filter(([, {right, wrong, none}]) => right + wrong + none)
      .map(([version, {right, wrong, none}]) =>
        text('results', {version: labels[version], right, wrong, none})).join('. ');
    place();
  }

  /** Mixes the versions again. */
  function restart() {
    answer = null;
    flipped = Math.random() < .5;
    panes.forEach((pane, index) => pane.classList.toggle('front', index === 0));
    load();
    draw();
  }

  function go(step) {
    state.photo = (state.photo + step + photos.length) % photos.length;
    [x, y] = photo().start;
    restart();
  }

  const swap = () => panes.forEach(pane => pane.classList.toggle('front'));

  function button(parent, text, key, action) {
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = text;
    button.dataset.key = key;
    button.addEventListener('click', action);
    parent.append(button);
  }

  for (const id in choices)
    for (const [key, text] of Object.entries(choices[id]))
      button($(id), text, key, () => {
        if (state[id] === key) return;
        state[id] = key;
        // the answer belongs to the way of comparing
        if (answer || id === 'mode' || id === 'version') restart(); else draw();
      });
  for (const [key, text] of Object.entries({0: 'A', 1: 'B', none: texts.cannotTell}))
    button($('answers'), text, key, () => {
      answer = key === 'none' ? 'none' : (key === '1') === flipped ? 'right' : 'wrong';
      scores[state.version][answer]++;
      draw();
      $('next').focus();
    });
  $('previous').addEventListener('click', () => go(-1));
  $('next').addEventListener('click', () => go(1));

  let drag = null;
  stage.addEventListener('pointerdown', event => {
    if (event.button || drag) return;
    drag = {id: event.pointerId, x: event.clientX, y: event.clientY, distance: 0};
    event.target.closest('.pane')?.setPointerCapture(event.pointerId);
  });
  stage.addEventListener('pointermove', event => {
    if (drag?.id !== event.pointerId) return;
    const dx = event.clientX - drag.x, dy = event.clientY - drag.y;
    Object.assign(drag, {x: event.clientX, y: event.clientY, distance: drag.distance + Math.abs(dx) + Math.abs(dy)});
    x -= dx / photo().width / scale();
    y -= dy / photo().height / scale();
    place();
  });
  stage.addEventListener('pointerup', event => {
    if (drag?.id !== event.pointerId) return;
    if (drag.distance < 6 && state.view === 'swap') swap();
    drag = null;
  });
  stage.addEventListener('pointercancel', () => drag = null);
  stage.addEventListener('keydown', event => {
    const move = {ArrowLeft: [-1, 0], ArrowRight: [1, 0], ArrowUp: [0, -1], ArrowDown: [0, 1]}[event.key];
    if (move) {
      x += move[0] * 60 / photo().width / scale();
      y += move[1] * 60 / photo().height / scale();
      place();
    } else if (event.key === ' ' && state.view === 'swap') {
      const focused = document.activeElement === panes.find(pane => pane.classList.contains('front'));
      swap();
      if (focused) panes.find(pane => pane.classList.contains('front')).focus();
    } else
      return;
    event.preventDefault();
  });

  $('compare').hidden = false;
  new ResizeObserver(place).observe(stage);
  restart();
}

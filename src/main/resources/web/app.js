// SPDX-License-Identifier: Apache-2.0
/* global cytoscape */
'use strict';

(function () {
  const STATE_URL = '/api/state';
  const EVENTS_URL = '/events';
  const POLL_MS = 1000;
  // While the page polls, it tries the stream again after this many polls in a row that succeed:
  // a page left out of the stream gets it back once a place is free.
  const STREAM_RETRY_POLLS = 30;
  const FIT_PADDING = 32;
  // A fit zooms in no further: with a few nodes the titles would be too large.
  const FIT_MAX_ZOOM = 1.25;
  // An automatic fit zooms out no further: with many nodes the labels would be too small to read.
  const FIT_MIN_ZOOM = 0.8;
  // What an automatic fit that leaves part of the graph out of view centres: the cycles and the
  // threads behind them.
  const FOCUS = '.deadlock, .unconfirmed, .victim';
  const TITLE = 'IPC Doctor';
  const NOTE_SEPARATOR = ' \u00b7 ';

  const page = {
    strip: document.getElementById('strip'),
    headline: document.getElementById('headline'),
    notes: document.getElementById('notes'),
    graph: document.getElementById('graph'),
    empty: document.getElementById('empty'),
    all: document.getElementById('all'),
    fit: document.getElementById('fit'),
    cycles: document.getElementById('cycles'),
    cyclesStale: document.getElementById('cycles-stale'),
    cycleList: document.getElementById('cycle-list'),
    selection: document.getElementById('selection'),
    selectionHint: document.getElementById('selection-hint'),
    warningsTitle: document.getElementById('warnings-title'),
    warningList: document.getElementById('warning-list'),
    sendHierarchy: document.getElementById('send-hierarchy')
  };
  // The hint of index.html, for no element selected or one.
  const SELECTION_HINT = page.selectionHint.textContent;

  // The last state and its text, the view and layout key of the positions drawn, the element
  // whose rows the panel shows, and the text of the rows, cycles and warnings shown.
  const shown = {
    state: null,
    text: null,
    graph: null,
    key: null,
    connected: true,
    selected: null,
    rows: null,
    cycles: null,
    shape: null,
    warnings: null
  };

  let cy = null;
  // Whether the view is as the last fit left it, automatic, by the Fit button or on a cycle: a
  // zoom or a pan by the user ends it, and only while it lasts does a resize fit the view again.
  let fitted = true;
  // The fit that a resize repeats: the automatic one, or that of the Fit button.
  let refit = autoFit;

  function colour(name) {
    return getComputedStyle(document.documentElement).getPropertyValue('--' + name).trim();
  }

  function rule(selector, style) {
    return { selector: selector, style: style };
  }

  function nodeStyle() {
    return [
      rule('node', {
        label: 'data(label)',
        color: colour('text'),
        shape: 'round-rectangle',
        'font-size': 10,
        'text-wrap': 'wrap',
        'text-max-width': 104,
        'text-valign': 'center',
        'text-halign': 'center'
      }),
      rule('node.thread', {
        width: 110,
        height: 44,
        'background-color': colour('thread'),
        'border-width': 1,
        'border-color': colour('thread-border')
      }),
      rule('node.process', {
        width: 130,
        height: 44,
        padding: 24,
        'background-color': colour('process'),
        'border-width': 1,
        'border-color': colour('process-border'),
        'text-valign': 'top',
        'text-margin-y': -4,
        'font-size': 11,
        'font-weight': 'bold'
      }),
      rule('node.idle', { color: colour('muted'), 'border-color': colour('line') }),
      rule('node.thread.soft', { 'border-style': 'dotted', 'border-width': 2 }),
      rule('node.process.partial', { 'border-style': 'dashed' }),
      // A box in the lower half of the ring: its title goes under it, away from the arrows.
      rule('node.process.below', { 'text-valign': 'bottom', 'text-margin-y': 4 })
    ].concat(markStyle());
  }

  // A thread takes the tint of its wait; a box, the border of its worst thread.
  function markStyle() {
    return [
      rule('node.thread.victim', {
        'border-color': colour('deadlock'),
        'border-style': 'dashed',
        'background-color': colour('victim-fill')
      }),
      rule('node.thread.unconfirmed', {
        'border-color': colour('pending'),
        'border-width': 2,
        'background-color': colour('pending-fill')
      }),
      // Behind a cycle not confirmed yet: as behind a confirmed one, in amber.
      rule('node.thread.victim.unconfirmed', {
        'border-style': 'dashed',
        'border-width': 1,
        'background-color': colour('thread')
      }),
      rule('node.thread.deadlock', {
        'border-color': colour('deadlock'),
        'border-width': 3,
        'background-color': colour('deadlock-fill')
      }),
      rule('node.process.unconfirmed', { 'border-color': colour('pending'), 'border-width': 2 }),
      rule('node.process.deadlock', { 'border-color': colour('deadlock'), 'border-width': 3 }),
      rule(':selected', {
        'underlay-color': colour('selected'),
        'underlay-opacity': 0.3,
        'underlay-padding': 6
      })
    ];
  }

  function tinted(selector, name) {
    return rule(selector, { 'line-color': colour(name), 'target-arrow-color': colour(name) });
  }

  // From the least to the most important: a later rule wins.
  function edgeStyle() {
    const kinds = ['send', 'reply', 'mutex', 'join'];
    return [
      rule('edge', {
        label: 'data(label)',
        color: colour('text'),
        width: 2,
        'font-size': 9,
        'curve-style': 'bezier',
        'target-arrow-shape': 'triangle',
        'text-background-color': colour('background'),
        'text-background-opacity': 0.85,
        'text-background-padding': 2
      }),
      // Two waits in opposite directions between two boxes would be drawn on one line.
      rule('edge:simple', {
        'curve-style': 'unbundled-bezier',
        'control-point-distances': 36,
        'control-point-weights': 0.5
      }),
      // A thread that waits on itself. The default loop is too small for a thread this wide: it is
      // not drawn, or hidden behind the thread. This one is an arch under the thread: with its label
      // it stays in the padding of the box and above the next row.
      rule('edge:loop', {
        'loop-direction': '180deg',
        'loop-sweep': '-120deg',
        'control-point-step-size': 50
      })
    ].concat(
      kinds.map((kind) => tinted('edge.' + kind, kind)),
      [rule('edge.open', { width: 1, 'line-style': 'dashed' })],
      kinds.map((kind) => tinted('edge.open.' + kind, 'open-' + kind)),
      [
        tinted('edge.victim', 'deadlock'),
        rule('edge.victim', { width: 1.5, 'line-style': 'dashed' }),
        tinted('edge.unconfirmed', 'pending'),
        rule('edge.unconfirmed', { width: 3 }),
        rule('edge.victim.unconfirmed', { width: 1.5, 'line-style': 'dashed' }),
        tinted('edge.deadlock', 'deadlock'),
        rule('edge.deadlock', { width: 5 })
      ]
    );
  }

  function hasClass(element, name) {
    return element.classes.split(' ').indexOf(name) >= 0;
  }

  // The default view: the elements that are not idle.
  function inView(element) {
    return !hasClass(element, 'idle');
  }

  // The graph and the cycles of a sample older than the strip: faded, and the cycles say so.
  function fade(stale) {
    page.graph.classList.toggle('dim', stale);
    page.cycles.classList.toggle('dim', stale);
    page.cyclesStale.hidden = !stale;
  }

  function showStrip(state) {
    page.strip.className = 'strip ' + state.status.toLowerCase();
    page.headline.textContent = state.headline;
    page.notes.textContent = state.notes.join(NOTE_SEPARATOR);
    document.title = state.status + ' - ' + TITLE;
    fade(state.stale);
  }

  function showDisconnected() {
    shown.connected = false;
    page.strip.className = 'strip disconnected';
    page.headline.textContent = 'Disconnected';
    document.title = 'Disconnected - ' + TITLE;
    fade(true);
  }

  // Adds an element, or updates the label, the detail and the classes of the one with its id.
  function upsert(element) {
    const existing = cy.getElementById(element.data.id);
    if (existing.empty()) {
      const group = element.data.source === undefined ? 'nodes' : 'edges';
      cy.add({ group: group, data: element.data, classes: element.classes });
    } else {
      existing.data({ label: element.data.label, detail: element.data.detail });
      existing.classes(element.classes);
    }
  }

  // The elements drawn become [nodes] and [edges]: parents come before their children.
  function sync(nodes, edges) {
    const elements = nodes.concat(edges);
    const ids = new Set(elements.map((element) => element.data.id));
    cy.elements().filter((element) => !ids.has(element.id())).remove();
    elements.forEach(upsert);
  }

  // A position only for the nodes without children: a box follows its threads.
  function place(nodes, all) {
    const parents = new Set(nodes.map((node) => node.data.parent));
    nodes.filter((node) => !parents.has(node.data.id)).forEach((node) => {
      const at = all ? node.atAll : node.at;
      cy.getElementById(node.data.id).position({ x: at.x, y: at.y });
    });
  }

  // Fits [elements] with the padding, then keeps the zoom between [floor] and FIT_MAX_ZOOM. True
  // when the floor holds: then part of the elements is out of view.
  function fitTo(elements, floor) {
    fitted = true;
    if (elements.empty()) {
      return false;
    }
    cy.fit(elements, FIT_PADDING);
    const zoom = cy.zoom();
    const limit = Math.min(Math.max(zoom, floor), FIT_MAX_ZOOM);
    if (limit !== zoom) {
      cy.zoom(limit);
      cy.center(elements);
    }
    return limit > zoom;
  }

  // When the nodes drawn change, and at a resize after that: the whole graph, unless its labels
  // would be too small to read. Then the whole graph still, centred, if it fits in the view without
  // the padding; else FOCUS, or else what is not idle, or else the whole graph.
  function autoFit() {
    refit = autoFit;
    const all = cy.elements();
    if (fitTo(all, FIT_MIN_ZOOM) && !fits(all)) {
      showPart([cy.elements(FOCUS), all.not('.idle'), all].find((elements) => elements.nonempty()));
    }
  }

  // Whether [elements] fit in the view at its zoom, without the padding.
  function fits(elements) {
    const box = elements.boundingBox();
    const zoom = cy.zoom();
    return box.w * zoom <= cy.width() && box.h * zoom <= cy.height();
  }

  // Centres [elements], or brings their top left corner to the margin if they do not fit in the
  // view.
  function showPart(elements) {
    if (fits(elements)) {
      cy.center(elements);
    } else {
      const box = elements.boundingBox();
      const zoom = cy.zoom();
      cy.pan({ x: FIT_PADDING - box.x1 * zoom, y: FIT_PADDING - box.y1 * zoom });
    }
  }

  // The Fit button: the whole graph, however small.
  function fitAll() {
    refit = fitAll;
    fitTo(cy.elements(), 0);
  }

  // The nodes move, and the view fits them, only when the view or its layout key changes. The
  // state changes at every sample, for its number: what is drawn, often not, and then nothing is
  // done. The idle elements that the default view leaves out do not count.
  function drawGraph(graph) {
    const all = page.all.checked;
    const nodes = all ? graph.nodes : graph.nodes.filter(inView);
    const edges = all ? graph.edges : graph.edges.filter(inView);
    const key = all ? 'all ' + graph.layout.all : 'active ' + graph.layout.active;
    // Before the first sample there is no graph at all.
    const empty = !all && nodes.length === 0 && graph.nodes.length > 0;
    // Each view places a node with its own position: that of the other view does not count. In the
    // view of every process the shelves follow the pids of the idle processes too.
    const unused = all ? 'at' : 'atAll';
    const placed = nodes.map((node) => Object.assign({}, node, { [unused]: undefined }));
    const text = key + ' ' + empty + ' ' + JSON.stringify([placed, edges]);
    if (text === shown.graph) {
      return;
    }
    shown.graph = text;
    const moved = key !== shown.key;
    cy.batch(() => {
      sync(nodes, edges);
      if (moved) {
        place(nodes, all);
      }
    });
    shown.key = key;
    if (moved) {
      autoFit();
    }
    page.empty.hidden = !empty;
  }

  function element(tag, className, text) {
    const created = document.createElement(tag);
    if (className) {
      created.className = className;
    }
    if (text !== undefined) {
      created.textContent = text;
    }
    return created;
  }

  function list(lines) {
    const items = element('ul');
    lines.forEach((line) => items.appendChild(element('li', '', line)));
    return items;
  }

  // Selects the threads of a cycle and brings them into view, with their boxes and their arrows:
  // the bounding box of a box takes in its title.
  function showMembers(members) {
    const ids = new Set(members);
    const threads = cy.nodes().filter((node) => ids.has(node.id()));
    cy.elements().unselect();
    threads.select();
    showSelection(null);
    if (threads.nonempty()) {
      fitTo(threads.union(threads.parent()).union(threads.outgoers('edge')), 0);
      refit = autoFit;
    }
  }

  function cycleTitle(cycle) {
    if (cycle.members.length === 0) {
      return element('p', 'cycle-note', cycle.title);
    }
    const title = element('button', 'cycle-title', cycle.title);
    title.type = 'button';
    title.addEventListener('click', () => showMembers(cycle.members));
    return title;
  }

  function cycleView(cycle) {
    const view = element('article', cycle.confirmed ? 'cycle confirmed' : 'cycle');
    view.appendChild(cycleTitle(cycle));
    if (cycle.threads.length > 0) {
      view.appendChild(list(cycle.threads));
    }
    if (cycle.victims.length > 0) {
      view.appendChild(element('h3', '', 'Blocked behind it'));
      view.appendChild(list(cycle.victims));
    }
    if (cycle.why.length > 0) {
      view.appendChild(element('h3', '', 'Why'));
      cycle.why.forEach((line) => view.appendChild(element('p', '', line)));
    }
    if (cycle.messagePassing) {
      view.appendChild(element('p', '')).appendChild(page.sendHierarchy.content.cloneNode(true));
    }
    return view;
  }

  // The count in a title changes at every sample: then only the titles change, and a click or
  // the focus on a title is not lost. The rest is built again when the cycles change.
  function showCycles(cycles) {
    const text = JSON.stringify(cycles);
    if (text === shown.cycles) {
      return;
    }
    shown.cycles = text;
    const shape = JSON.stringify(cycles.map((cycle) => Object.assign({}, cycle, { title: '' })));
    if (shape === shown.shape) {
      page.cycleList.querySelectorAll('.cycle-title, .cycle-note').forEach((title, i) => {
        title.textContent = cycles[i].title;
      });
    } else {
      shown.shape = shape;
      page.cycles.hidden = cycles.length === 0;
      page.cycleList.replaceChildren(...cycles.map(cycleView));
    }
  }

  // The rows of the element [id], or of the one shown before if it is still drawn. Built again
  // only when they change: text selected in them stays selected.
  function showSelection(id) {
    const selected = id === null ? cy.collection() : cy.getElementById(id);
    shown.selected = selected.nonempty() ? id : null;
    const rows = selected.nonempty() ? selected.data('detail') : [];
    const text = JSON.stringify(rows);
    if (text !== shown.rows) {
      shown.rows = text;
      page.selection.replaceChildren();
      rows.forEach((row) => {
        page.selection.appendChild(element('dt', '', row[0]));
        page.selection.appendChild(element('dd', '', row[1]));
      });
      page.selectionHint.hidden = rows.length > 0;
    }
    showHint();
  }

  // While no rows are shown, the hint says how many threads are selected, if more than one: a
  // click on the title of a cycle selects its threads.
  function showHint() {
    const count = cy.nodes('.thread:selected').length;
    const many = count + ' threads selected. Click one for its details.';
    const text = count > 1 ? many : SELECTION_HINT;
    if (page.selectionHint.textContent !== text) {
      page.selectionHint.textContent = text;
    }
  }

  function showWarnings(warnings) {
    const text = JSON.stringify(warnings);
    if (text !== shown.warnings) {
      shown.warnings = text;
      page.warningsTitle.textContent = 'Warnings (' + warnings.length + ')';
      page.warningList.replaceChildren(...warnings.map((line) => element('li', '', line)));
    }
  }

  function render(state) {
    shown.state = state;
    showStrip(state);
    drawGraph(state.graph);
    showCycles(state.cycles);
    showSelection(shown.selected);
    showWarnings(state.warnings);
  }

  function receive(text) {
    if (text !== shown.text || !shown.connected) {
      const state = JSON.parse(text);
      shown.text = text;
      shown.connected = true;
      render(state);
    }
  }

  function readText(response) {
    if (!response.ok) {
      throw new Error('status ' + response.status);
    }
    return response.text();
  }

  // Polling, once the stream is closed for good, [done] polls in a row after the stream closed or
  // the last failure. A poll that fails, then one that succeeds: the server is back, and the stream
  // opens again. So it does after STREAM_RETRY_POLLS polls that succeed.
  function poll(failed, done) {
    fetch(STATE_URL, { cache: 'no-store' })
      .then(readText)
      .then((text) => {
        receive(text);
        if (failed || done + 1 >= STREAM_RETRY_POLLS) {
          listen();
        } else {
          window.setTimeout(() => poll(false, done + 1), POLL_MS);
        }
      })
      .catch(() => {
        showDisconnected();
        window.setTimeout(() => poll(true, 0), POLL_MS);
      });
  }

  // While the browser tries the stream again by itself, the page is disconnected. When it gives up
  // (after a 503, for example), the page polls.
  function listen() {
    const events = new EventSource(EVENTS_URL);
    events.addEventListener('state', (event) => receive(event.data));
    events.addEventListener('error', () => {
      if (events.readyState === EventSource.CLOSED) {
        poll(false, 0);
      } else {
        showDisconnected();
      }
    });
  }

  function start() {
    cy = cytoscape({
      container: page.graph,
      style: nodeStyle().concat(edgeStyle()),
      elements: [],
      layout: { name: 'preset' },
      autoungrabify: true,
      boxSelectionEnabled: false,
      minZoom: 0.05,
      maxZoom: 4
    });
    cy.on('tap', 'node, edge', (event) => showSelection(event.target.id()));
    cy.on('tap', (event) => {
      if (event.target === cy) {
        showSelection(null);
      }
    });
    // A tap on the background unselects after the tap event: the count follows the selection.
    cy.on('select unselect', 'node', showHint);
    // Zoom and pan by the user, with the wheel, a pinch or a drag; the fits of the page emit none.
    cy.on('scrollzoom pinchzoom dragpan', () => {
      fitted = false;
    });
    page.fit.addEventListener('click', fitAll);
    page.all.addEventListener('change', () => {
      if (shown.state !== null) {
        drawGraph(shown.state.graph);
        showSelection(shown.selected);
      }
    });
    // After a fit on a cycle, the automatic fit: what the resize leaves out of view comes back.
    window.addEventListener('resize', () => {
      cy.resize();
      if (fitted) {
        refit();
      }
    });
    listen();
  }

  start();
}());

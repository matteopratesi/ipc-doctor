// SPDX-License-Identifier: Apache-2.0
/* global cytoscape */
'use strict';

(function () {
  const STATE_URL = '/api/state';
  const POLL_MS = 1000;
  const FIT_PADDING = 32;
  const TITLE = 'IPC Doctor';
  const NOTE_SEPARATOR = ' \u00b7 ';

  const page = {
    strip: document.getElementById('strip'),
    headline: document.getElementById('headline'),
    notes: document.getElementById('notes'),
    graph: document.getElementById('graph'),
    fit: document.getElementById('fit')
  };

  // The text of the last state received, and the layout key of the positions drawn.
  const shown = { text: null, key: null, connected: true };

  let cy = null;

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
      rule('node.process.partial', { 'border-style': 'dashed' })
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
      rule('node.thread.deadlock', {
        'border-color': colour('deadlock'),
        'border-width': 3,
        'background-color': colour('deadlock-fill')
      }),
      rule('node.process.unconfirmed', { 'border-color': colour('pending'), 'border-width': 2 }),
      rule('node.process.deadlock', { 'border-color': colour('deadlock'), 'border-width': 3 })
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

  function showStrip(state) {
    page.strip.className = 'strip ' + state.status.toLowerCase();
    page.headline.textContent = state.headline;
    page.notes.textContent = state.notes.join(NOTE_SEPARATOR);
    document.title = state.status + ' - ' + TITLE;
    page.graph.classList.toggle('dim', state.stale);
  }

  function showDisconnected() {
    shown.connected = false;
    page.strip.className = 'strip disconnected';
    page.headline.textContent = 'Disconnected';
    document.title = 'Disconnected - ' + TITLE;
    page.graph.classList.add('dim');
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
  function place(nodes) {
    const parents = new Set(nodes.map((node) => node.data.parent));
    nodes.filter((node) => !parents.has(node.data.id)).forEach((node) => {
      cy.getElementById(node.data.id).position({ x: node.at.x, y: node.at.y });
    });
  }

  function fit() {
    cy.fit(undefined, FIT_PADDING);
  }

  // The nodes move, and the view fits them, only when the layout key changes.
  function render(state) {
    showStrip(state);
    const nodes = state.graph.nodes.filter(inView);
    const edges = state.graph.edges.filter(inView);
    const key = state.graph.layout.active;
    const moved = key !== shown.key;
    cy.batch(() => {
      sync(nodes, edges);
      if (moved) {
        place(nodes);
      }
    });
    shown.key = key;
    if (moved) {
      fit();
    }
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

  function poll() {
    fetch(STATE_URL, { cache: 'no-store' })
      .then(readText)
      .then(receive)
      .catch(showDisconnected)
      .finally(() => {
        window.setTimeout(poll, POLL_MS);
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
    page.fit.addEventListener('click', fit);
    window.addEventListener('resize', () => {
      cy.resize();
    });
    poll();
  }

  start();
}());

"use strict";

(() => {
  const select = id => document.getElementById(id);
  const ui = {
    section: select("explorer"), title: select("explorer-title"), model: select("explorer-model"),
    version: select("explorer-version"), description: select("view-description"),
    search: select("model-search"), type: select("model-type"), summary: select("view-summary"),
    warnings: select("view-warnings"), error: select("view-error"), retry: select("retry-view"),
    content: select("explorer-content"), graphPanel: select("graph-panel"),
    capabilitiesPanel: select("capabilities-panel"), graph: select("relationship-graph"),
    map: select("capability-map"), empty: select("view-empty"), list: select("element-list"),
    index: select("element-index"), detail: select("element-detail"),
    tabs: [...document.querySelectorAll("[data-view]")],
  };
  const state = { job: null, view: "graph", data: null, selected: null, serial: 0, controller: null, cache: new Map(), frame: null, initialFrame: null, drag: null };
  const numbers = new Intl.NumberFormat();
  const svgNamespace = "http://www.w3.org/2000/svg";

  function html(tag, className, text) {
    const element = document.createElement(tag);
    if (className) element.className = className;
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function svg(tag, attributes = {}, text) {
    const element = document.createElementNS(svgNamespace, tag);
    for (const [key, value] of Object.entries(attributes)) element.setAttribute(key, String(value));
    if (text !== undefined) element.textContent = text;
    return element;
  }

  function localName(value) {
    return typeof value === "string" ? value.split(/[#/]/).pop() || value : "Element";
  }

  function label(element) {
    return element.label || element.sourceId || localName(element.id);
  }

  function typeName(element) {
    return localName(element.type || element.types?.[0] || "Element");
  }

  function conceptButton(element, className = "concept-link", caption = label(element)) {
    const button = html("button", className, caption);
    button.type = "button";
    button.dataset.concept = element.id;
    button.setAttribute("aria-pressed", String(state.selected === element.id));
    button.addEventListener("click", () => showDetail(element.id));
    return button;
  }

  function resetDetail() {
    state.selected = null;
    ui.detail.replaceChildren(html("p", "section-number", "Element detail"), html("h3", "", "Select an element"), html("p", "", "Select a graph node or capability to see its identity, documentation and relationships."));
  }

  function showDetail(identifier) {
    const element = state.data?.nodes.find(candidate => candidate.id === identifier);
    if (!element) return;
    state.selected = identifier;
    ui.section.querySelectorAll("[data-concept]").forEach(control => {
      const selected = control.dataset.concept === identifier;
      control.classList.toggle("is-selected", selected);
      control.setAttribute("aria-pressed", String(selected));
    });
    ui.detail.replaceChildren(html("p", "section-number", "Element detail"), html("h3", "", label(element)), html("p", "detail-type", typeName(element)));
    const properties = html("dl", "detail-properties");
    for (const [name, value] of [["Source identifier", element.sourceId], ["Concept IRI", element.id], ["RDF types", (element.types || [element.type]).filter(Boolean).join("\n")]]) {
      if (!value) continue;
      properties.append(html("dt", "", name), html("dd", "", value));
    }
    ui.detail.append(properties);
    if (element.detailsTruncated) ui.detail.append(html("p", "detail-notice", "Long metadata was shortened for this view. The unchanged linked-data download retains the source values."));
    if (element.documentation) ui.detail.append(html("h4", "", "Documentation"), html("p", "detail-documentation", element.documentation));
    const relationships = state.data.edges.filter(edge => edge.source === identifier || edge.target === identifier);
    ui.detail.append(html("h4", "", `Relationships in this view (${relationships.length})`));
    if (!relationships.length) ui.detail.append(html("p", "", "No relationships in the loaded view."));
    const byId = new Map(state.data.nodes.map(candidate => [candidate.id, candidate]));
    const list = html("ul", "detail-relationships");
    for (const edge of relationships) {
      const outgoing = edge.source === identifier;
      const other = byId.get(outgoing ? edge.target : edge.source);
      const item = html("li", "");
      item.append(html("span", "relationship-direction", `${outgoing ? "→" : "←"} ${typeName(edge)}`));
      if (other) item.append(conceptButton(other));
      if (edge.label && edge.label !== typeName(edge)) item.append(html("span", "relationship-label", edge.label));
      const identity = html("details", "relationship-identity");
      identity.append(html("summary", "", "Relationship identity"), html("p", "", edge.id));
      item.append(identity);
      list.append(item);
    }
    ui.detail.append(list);
  }

  function validateData(data) {
    if (!data || !Array.isArray(data.nodes) || !Array.isArray(data.edges)) throw new Error("The server returned an unreadable model view.");
    if (data.nodes.some(element => typeof element.id !== "string") || data.edges.some(edge => typeof edge.id !== "string" || typeof edge.source !== "string" || typeof edge.target !== "string")) throw new Error("The model view contains incomplete identities.");
    return data;
  }

  async function loadView() {
    state.controller?.abort();
    const serial = ++state.serial;
    const key = `${state.job.id}:${state.view}`;
    state.data = null;
    ui.error.hidden = true;
    ui.retry.hidden = true;
    ui.content.hidden = true;
    ui.warnings.hidden = true;
    ui.summary.textContent = `Loading ${state.view === "graph" ? "relationships" : "capabilities"} from the converted RDF…`;
    ui.section.setAttribute("aria-busy", "true");
    resetDetail();
    const controller = new AbortController();
    state.controller = controller;
    const timeout = window.setTimeout(() => controller.abort(), 60000);
    try {
      let data = state.cache.get(key);
      if (!data) {
        const response = await fetch(`/api/imports/${encodeURIComponent(state.job.id)}/${state.view}`, { signal: controller.signal });
        const body = await response.json().catch(() => null);
        if (!response.ok) throw new Error(body?.error || `The view could not load (${response.status}).`);
        data = validateData(body);
        state.cache.set(key, data);
      }
      if (serial !== state.serial) return;
      state.data = data;
      ui.type.replaceChildren(html("option", "", "All types"));
      ui.type.firstElementChild.value = "";
      const types = [...new Set(data.nodes.map(element => element.type || element.types?.[0] || "Element"))].sort((first, second) => localName(first).localeCompare(localName(second)));
      for (const type of types) {
        const option = html("option", "", localName(type));
        option.value = type;
        ui.type.append(option);
      }
      ui.content.hidden = false;
      renderView();
    } catch (error) {
      if (serial !== state.serial) return;
      ui.summary.textContent = "This view is not available yet.";
      ui.error.textContent = error.name === "AbortError" ? "Loading timed out. Try again; you do not need to re-upload your model." : error.message;
      ui.error.hidden = false;
      ui.retry.hidden = false;
    } finally {
      window.clearTimeout(timeout);
      if (serial === state.serial) ui.section.setAttribute("aria-busy", "false");
    }
  }

  function setView(view) {
    state.view = view;
    ui.search.value = "";
    ui.type.value = "";
    for (const tab of ui.tabs) {
      tab.setAttribute("aria-selected", String(tab.dataset.view === view));
      tab.tabIndex = tab.dataset.view === view ? 0 : -1;
    }
    ui.graphPanel.hidden = view !== "graph";
    ui.capabilitiesPanel.hidden = view !== "capabilities";
    ui.description.textContent = view === "graph"
      ? "A semantic view of the converted elements and qualified relationships, not a reconstruction of the original ArchiMate diagram. Arrows follow source → target."
      : "A capability hierarchy from the converted composition and aggregation relationships. No maturity, cost or heat values are inferred.";
    loadView();
  }

  function open(job, view = "graph") {
    state.job = job;
    ui.section.hidden = false;
    ui.model.textContent = job.filename || "Imported model";
    ui.version.textContent = `Import / version ${job.id}${job.validation?.status === "nonconforming" ? " · Validation findings present" : ""}`;
    setView(view);
    ui.title.focus({ preventScroll: true });
    ui.section.scrollIntoView({ behavior: "instant", block: "start" });
  }

  function renderWarnings() {
    const messages = [...(state.data.warnings || [])];
    if (state.data.truncated) messages.unshift(`Bounded view: up to ${numbers.format(state.data.limits?.nodes || 500)} elements and ${numbers.format(state.data.limits?.edges || 1500)} relationships. Filtering searches only the loaded subset.`);
    if (state.view === "capabilities") {
      const cycles = state.data.cycles || [];
      const shared = state.data.multipleParents || [];
      if (cycles.length) messages.push(`${cycles.length} hierarchy cycle group${cycles.length === 1 ? "" : "s"} detected. Members are shown once in diagnostic groups; no infinite nesting is inferred.`);
      if (shared.length) messages.push(`${shared.length} shared capabilit${shared.length === 1 ? "y has" : "ies have"} multiple parents. Repeated cards refer to the same concept.`);
      if (state.data.truncated) messages.push("Hierarchy diagnostics apply only to the displayed subset; apparent roots may have parents outside it.");
    }
    ui.warnings.replaceChildren(...messages.map(message => html("p", "", message)));
    ui.warnings.hidden = !messages.length;
  }

  function renderView() {
    if (!state.data) return;
    const search = ui.search.value.trim().toLocaleLowerCase();
    const selectedType = ui.type.value;
    const matching = state.data.nodes.filter(element => {
      const text = [label(element), element.sourceId, element.id, element.documentation, ...(element.types || [element.type])].filter(Boolean).join(" ").toLocaleLowerCase();
      return (!search || text.includes(search)) && (!selectedType || (element.type || element.types?.[0] || "Element") === selectedType);
    });
    const matches = new Set(matching.map(element => element.id));
    let nodes = matching;
    if (state.view === "capabilities" && (search || selectedType)) {
      const included = new Set(matches);
      const parents = new Map();
      for (const edge of state.data.edges) {
        if (!parents.has(edge.target)) parents.set(edge.target, []);
        parents.get(edge.target).push(edge.source);
      }
      const pending = [...included];
      for (let index = 0; index < pending.length; index += 1) {
        for (const parent of parents.get(pending[index]) || []) {
          if (!included.has(parent)) { included.add(parent); pending.push(parent); }
        }
      }
      nodes = state.data.nodes.filter(element => included.has(element.id));
    }
    const includedIds = new Set(nodes.map(element => element.id));
    const edges = state.data.edges.filter(edge => includedIds.has(edge.source) && includedIds.has(edge.target));
    const totals = state.data.totals || { nodes: state.data.nodes.length, edges: state.data.edges.length };
    ui.summary.textContent = `${numbers.format(nodes.length)} of ${numbers.format(totals.nodes)} ${state.view === "capabilities" ? "capabilities" : "elements"} · ${numbers.format(edges.length)} of ${numbers.format(totals.edges)} relationships${search || selectedType ? ` · ${matching.length} filter matches${state.view === "capabilities" ? "; ancestor context retained" : ""}` : ""}`;
    renderWarnings();
    ui.empty.hidden = nodes.length > 0;
    ui.index.hidden = nodes.length === 0;
    ui.graph.hidden = nodes.length === 0;
    ui.empty.textContent = state.data.nodes.length === 0
      ? state.data.emptyMessage || (state.view === "capabilities" ? "This model has no capabilities. Try the relationship graph to explore its other elements." : "No architecture elements were found in this converted model.")
      : "No elements match these filters. Clear the filters to return to the loaded model.";
    ui.list.replaceChildren(...nodes.map(element => {
      const item = html("div", "element-list-item");
      item.append(conceptButton(element), html("span", "", typeName(element)));
      return item;
    }));
    if (state.selected && !includedIds.has(state.selected)) resetDetail();
    if (state.view === "graph") renderGraph(nodes, edges);
    else renderCapabilities(nodes, edges, matches);
    if (state.selected) showDetail(state.selected);
  }

  function positionsFor(nodes, edges) {
    const positions = new Map();
    const sorted = [...nodes].sort((first, second) => typeName(first).localeCompare(typeName(second)) || label(first).localeCompare(label(second)) || first.id.localeCompare(second.id));
    const columns = Math.max(1, Math.ceil(Math.sqrt(nodes.length * 1.3)));
    for (const [index, element] of sorted.entries()) positions.set(element.id, { x: 120 + (index % columns) * 245, y: 100 + Math.floor(index / columns) * 160 });
    if (nodes.length > 140 || nodes.length < 2) return positions;
    const points = [...positions.values()];
    const springs = edges.filter(edge => edge.source !== edge.target);
    for (let step = 0; step < 75; step += 1) {
      const forces = new Map([...positions.keys()].map(identifier => [identifier, { x: 0, y: 0 }]));
      for (let first = 0; first < sorted.length; first += 1) {
        const point = points[first];
        const force = forces.get(sorted[first].id);
        for (let second = first + 1; second < sorted.length; second += 1) {
          const other = points[second];
          const deltaX = point.x - other.x;
          const deltaY = point.y - other.y;
          const distance = Math.max(10, Math.hypot(deltaX, deltaY));
          const strength = Math.min(30, 18000 / (distance * distance));
          const otherForce = forces.get(sorted[second].id);
          const horizontal = deltaX / distance * strength;
          const vertical = deltaY / distance * strength;
          force.x += horizontal; force.y += vertical;
          otherForce.x -= horizontal; otherForce.y -= vertical;
        }
      }
      for (const edge of springs) {
        const source = positions.get(edge.source);
        const target = positions.get(edge.target);
        const deltaX = target.x - source.x;
        const deltaY = target.y - source.y;
        const distance = Math.max(1, Math.hypot(deltaX, deltaY));
        const strength = (distance - 270) * .015;
        forces.get(edge.source).x += deltaX / distance * strength;
        forces.get(edge.source).y += deltaY / distance * strength;
        forces.get(edge.target).x -= deltaX / distance * strength;
        forces.get(edge.target).y -= deltaY / distance * strength;
      }
      for (const [identifier, position] of positions) {
        const force = forces.get(identifier);
        position.x += Math.max(-8, Math.min(8, force.x));
        position.y += Math.max(-8, Math.min(8, force.y));
      }
    }
    return positions;
  }

  function boundary(point, toward) {
    const deltaX = toward.x - point.x;
    const deltaY = toward.y - point.y;
    const scale = 1 / Math.max(Math.abs(deltaX) / 84, Math.abs(deltaY) / 32, .001);
    return { x: point.x + deltaX * scale, y: point.y + deltaY * scale };
  }

  function renderGraph(nodes, edges) {
    ui.graph.replaceChildren();
    if (!nodes.length) return;
    const definitions = svg("defs");
    const marker = svg("marker", { id: "relationship-arrow", viewBox: "0 0 10 10", refX: 9, refY: 5, markerWidth: 7, markerHeight: 7, orient: "auto-start-reverse" });
    marker.append(svg("path", { d: "M 0 0 L 10 5 L 0 10 z", fill: "#648377" }));
    definitions.append(marker);
    ui.graph.append(definitions);
    const positions = positionsFor(nodes, edges);
    const parallel = new Map();
    for (const edge of edges) {
      const key = JSON.stringify([edge.source, edge.target].sort());
      if (!parallel.has(key)) parallel.set(key, []);
      parallel.get(key).push(edge);
    }
    const edgeLayer = svg("g", { class: "graph-edges" });
    for (const group of parallel.values()) {
      for (const [index, edge] of group.entries()) {
        const source = positions.get(edge.source);
        const target = positions.get(edge.target);
        let path;
        let caption;
        if (edge.source === edge.target) {
          const reach = 125 + index * 27;
          path = `M ${source.x + 84} ${source.y + 17} C ${source.x + reach} ${source.y + 95 + index * 15}, ${source.x + reach} ${source.y - 95 - index * 15}, ${source.x + 84} ${source.y - 17}`;
          caption = { x: source.x + reach, y: source.y - 48 - index * 15 };
        } else {
          const direction = edge.source.localeCompare(edge.target) <= 0 ? 1 : -1;
          const deltaX = (target.x - source.x) * direction;
          const deltaY = (target.y - source.y) * direction;
          const distance = Math.max(1, Math.hypot(deltaX, deltaY));
          const offset = (index - (group.length - 1) / 2) * 58;
          const control = { x: (source.x + target.x) / 2 - deltaY / distance * offset, y: (source.y + target.y) / 2 + deltaX / distance * offset };
          const start = boundary(source, control);
          const end = boundary(target, control);
          path = `M ${start.x} ${start.y} Q ${control.x} ${control.y} ${end.x} ${end.y}`;
          caption = { x: (start.x + 2 * control.x + end.x) / 4, y: (start.y + 2 * control.y + end.y) / 4 - 5 };
        }
        const wrapper = svg("g", { class: "graph-edge", "data-relationship": edge.id });
        wrapper.append(svg("title", {}, `${typeName(edge)}${edge.label ? ` · ${edge.label}` : ""}\n${edge.id}`), svg("path", { d: path, "marker-end": "url(#relationship-arrow)" }), svg("text", { x: caption.x, y: caption.y, "text-anchor": "middle" }, typeName(edge)));
        edgeLayer.append(wrapper);
      }
    }
    ui.graph.append(edgeLayer);
    const nodeLayer = svg("g", { class: "graph-nodes" });
    for (const element of nodes) {
      const point = positions.get(element.id);
      const wrapper = svg("g", { class: "graph-node", transform: `translate(${point.x},${point.y})`, tabindex: 0, role: "button", "data-concept": element.id, "aria-label": `${label(element)}, ${typeName(element)}. Show details.`, "aria-pressed": false });
      wrapper.append(svg("title", {}, `${label(element)}\n${typeName(element)}\n${element.id}`), svg("rect", { x: -84, y: -32, width: 168, height: 64, rx: 8 }), svg("text", { x: -71, y: -12, class: "graph-node-type" }, typeName(element).slice(0, 25)));
      const name = label(element);
      const firstLine = name.length > 23 ? name.slice(0, 22) : name;
      wrapper.append(svg("text", { x: -71, y: 7, class: "graph-node-label" }, firstLine));
      if (name.length > 23) wrapper.append(svg("text", { x: -71, y: 22, class: "graph-node-label" }, name.length > 44 ? `${name.slice(22, 42)}…` : name.slice(22)));
      wrapper.addEventListener("click", () => showDetail(element.id));
      wrapper.addEventListener("keydown", event => {
        if (event.key === "Enter" || event.key === " ") { event.preventDefault(); showDetail(element.id); }
      });
      nodeLayer.append(wrapper);
    }
    ui.graph.append(nodeLayer);
    const points = [...positions.values()];
    const minimumX = Math.min(...points.map(point => point.x)) - 150;
    const minimumY = Math.min(...points.map(point => point.y)) - 120;
    const width = Math.max(480, Math.max(...points.map(point => point.x)) - minimumX + 220);
    const height = Math.max(340, Math.max(...points.map(point => point.y)) - minimumY + 150);
    state.initialFrame = { x: minimumX, y: minimumY, width, height };
    state.frame = { ...state.initialFrame };
    applyFrame();
  }

  function applyFrame() {
    if (state.frame) ui.graph.setAttribute("viewBox", `${state.frame.x} ${state.frame.y} ${state.frame.width} ${state.frame.height}`);
  }

  function zoom(factor) {
    if (!state.frame || !state.initialFrame) return;
    const ratio = state.frame.width * factor / state.initialFrame.width;
    if (ratio < .06 || ratio > 3) return;
    state.frame.x += state.frame.width * (1 - factor) / 2;
    state.frame.y += state.frame.height * (1 - factor) / 2;
    state.frame.width *= factor;
    state.frame.height *= factor;
    applyFrame();
  }

  function renderCapabilities(nodes, edges, matches) {
    ui.map.replaceChildren();
    const byId = new Map(nodes.map(element => [element.id, element]));
    const children = new Map(nodes.map(element => [element.id, []]));
    const parents = new Map(nodes.map(element => [element.id, new Set()]));
    for (const edge of edges) {
      children.get(edge.source).push(edge);
      parents.get(edge.target).add(edge.source);
    }
    const cycles = (state.data.cycles || []).map(group => group.filter(identifier => byId.has(identifier))).filter(group => group.length);
    const cyclic = new Set(cycles.flat());
    const expanded = new Set();
    const referenced = new Set();
    const filtered = Boolean(ui.search.value.trim() || ui.type.value);
    function tile(identifier, depth, incoming) {
      const element = byId.get(identifier);
      const card = html("article", `capability-card${filtered && !matches.has(identifier) ? " is-context" : ""}`);
      card.dataset.capability = identifier;
      if (incoming) card.append(html("p", "capability-relation", `↓ ${typeName(incoming)}`));
      card.append(conceptButton(element, "capability-title"));
      if (parents.get(identifier).size > 1) card.append(html("p", "capability-shared", `Shared · ${parents.get(identifier).size} parents`));
      referenced.add(identifier);
      const outgoing = children.get(identifier);
      if (cyclic.has(identifier) || expanded.has(identifier) || depth >= 4) {
        if (cyclic.has(identifier)) card.append(html("p", "capability-reference", "Cycle member · inspect relationships"));
        else if (outgoing.length) card.append(html("p", "capability-reference", "Branch reference · inspect relationships"));
        return card;
      }
      expanded.add(identifier);
      if (outgoing.length) {
        const childGrid = html("div", "capability-children");
        for (const edge of outgoing) childGrid.append(tile(edge.target, depth + 1, edge));
        card.append(childGrid);
      }
      return card;
    }
    const roots = nodes.filter(element => !cyclic.has(element.id) && (parents.get(element.id).size === 0 || [...parents.get(element.id)].every(parent => cyclic.has(parent))));
    for (const root of roots) ui.map.append(tile(root.id, 0));
    for (const [index, cycle] of cycles.entries()) {
      const group = html("section", "capability-cycle");
      group.append(html("h3", "", `Hierarchy cycle ${index + 1}`), html("p", "", "These concepts participate in a cycle. Their recorded relationships remain available in element details."));
      const members = html("div", "capability-cycle-members");
      for (const identifier of cycle) members.append(tile(identifier, 0));
      group.append(members);
      ui.map.append(group);
    }
    const unexpanded = nodes.filter(element => !referenced.has(element.id));
    if (unexpanded.length) {
      const remainder = html("section", "capability-continuation");
      remainder.append(html("h3", "", "Further branches"), html("p", "", "Deeper concepts are shown here to keep the map readable. Select a concept to inspect its exact parent and child relationships."));
      for (const element of unexpanded) {
        if (!referenced.has(element.id)) remainder.append(tile(element.id, 0));
      }
      ui.map.append(remainder);
    }
  }

  ui.tabs.forEach(tab => {
    tab.addEventListener("click", () => setView(tab.dataset.view));
    tab.addEventListener("keydown", event => {
      if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
      event.preventDefault();
      const target = event.key === "Home" ? ui.tabs[0] : event.key === "End" ? ui.tabs[1] : ui.tabs.find(candidate => candidate !== tab);
      target.focus();
      setView(target.dataset.view);
    });
  });
  ui.search.addEventListener("input", renderView);
  ui.type.addEventListener("change", renderView);
  select("clear-model-filters").addEventListener("click", () => { ui.search.value = ""; ui.type.value = ""; renderView(); });
  ui.retry.addEventListener("click", loadView);
  select("close-explorer").addEventListener("click", () => {
    state.serial += 1;
    state.controller?.abort();
    ui.section.hidden = true;
    document.querySelector(`[data-import-id="${CSS.escape(state.job.id)}"]`)?.focus();
  });
  select("zoom-in").addEventListener("click", () => zoom(.8));
  select("zoom-out").addEventListener("click", () => zoom(1.25));
  select("reset-graph").addEventListener("click", () => { if (state.initialFrame) state.frame = { ...state.initialFrame }; applyFrame(); });
  ui.graph.addEventListener("pointerdown", event => {
    if (event.target.closest("[data-concept]") || !state.frame || event.button !== 0) return;
    state.drag = { clientX: event.clientX, clientY: event.clientY, frame: { ...state.frame } };
    ui.graph.setPointerCapture(event.pointerId);
    ui.graph.classList.add("is-panning");
  });
  ui.graph.addEventListener("pointermove", event => {
    if (!state.drag) return;
    const rectangle = ui.graph.getBoundingClientRect();
    const scale = Math.max(state.drag.frame.width / rectangle.width, state.drag.frame.height / rectangle.height);
    state.frame.x = state.drag.frame.x - (event.clientX - state.drag.clientX) * scale;
    state.frame.y = state.drag.frame.y - (event.clientY - state.drag.clientY) * scale;
    applyFrame();
  });
  for (const name of ["pointerup", "pointercancel", "lostpointercapture"]) ui.graph.addEventListener(name, () => { state.drag = null; ui.graph.classList.remove("is-panning"); });
  ui.graph.addEventListener("keydown", event => {
    if (event.target !== ui.graph || !state.frame) return;
    if (["+", "="].includes(event.key)) zoom(.8);
    else if (event.key === "-") zoom(1.25);
    else if (["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(event.key)) {
      state.frame.x += ({ ArrowLeft: -.1, ArrowRight: .1 }[event.key] || 0) * state.frame.width;
      state.frame.y += ({ ArrowUp: -.1, ArrowDown: .1 }[event.key] || 0) * state.frame.height;
      applyFrame();
    } else return;
    event.preventDefault();
  });
  window.LinkedArchiViews = { open };
})();

#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');

function fail(msg) {
  console.error('ERROR: ' + msg);
  process.exit(1);
}

const inputPath = process.argv[2];
const outputPath = process.argv[3];

if (!inputPath || !outputPath) {
  fail('Usage: node ua-tour-analyze.js <input.json> <output.json>');
}

let raw;
try {
  raw = fs.readFileSync(inputPath, 'utf8');
} catch (e) {
  fail('Could not read input file: ' + e.message);
}

let data;
try {
  data = JSON.parse(raw);
} catch (e) {
  fail('Invalid JSON in input file: ' + e.message);
}

const nodes = Array.isArray(data.nodes) ? data.nodes : [];
const edges = Array.isArray(data.edges) ? data.edges : [];
const layers = Array.isArray(data.layers) ? data.layers : [];

const nodeById = new Map();
for (const n of nodes) {
  if (n && n.id) nodeById.set(n.id, n);
}

// Filter edges to only those whose source and target exist among nodes
// (input may reference class-level ids not present in nodes, e.g. AutoConfiguration.imports)
const validEdges = edges.filter(e => nodeById.has(e.source) && nodeById.has(e.target));

// --- A & B: Fan-in / Fan-out ---
const fanIn = new Map();
const fanOut = new Map();
for (const n of nodes) {
  fanIn.set(n.id, 0);
  fanOut.set(n.id, 0);
}
for (const e of validEdges) {
  fanOut.set(e.source, (fanOut.get(e.source) || 0) + 1);
  fanIn.set(e.target, (fanIn.get(e.target) || 0) + 1);
}

const fanInRanking = [...fanIn.entries()]
  .map(([id, count]) => ({ id, fanIn: count, name: nodeById.get(id).name }))
  .sort((a, b) => b.fanIn - a.fanIn)
  .slice(0, 20);

const fanOutRanking = [...fanOut.entries()]
  .map(([id, count]) => ({ id, fanOut: count, name: nodeById.get(id).name }))
  .sort((a, b) => b.fanOut - a.fanOut)
  .slice(0, 20);

// --- C: Entry point candidates ---
const entryFilenames = new Set([
  'index.ts', 'index.js', 'main.ts', 'main.js', 'app.ts', 'app.js',
  'server.ts', 'server.js', 'mod.rs', 'main.go', 'main.py', 'main.rs',
  'manage.py', 'app.py', 'wsgi.py', 'asgi.py', 'run.py', '__main__.py',
  'Application.java', 'Main.java', 'Program.cs', 'config.ru', 'index.php',
  'App.swift', 'Application.kt', 'main.cpp', 'main.c'
]);

const fanOutValues = [...fanOut.values()];
const fanInValues = [...fanIn.values()];

function percentileThreshold(values, percentile, fromTop) {
  const sorted = [...values].sort((a, b) => a - b);
  if (sorted.length === 0) return 0;
  const idx = fromTop
    ? Math.floor(sorted.length * (1 - percentile))
    : Math.floor(sorted.length * percentile);
  const clamped = Math.max(0, Math.min(sorted.length - 1, idx));
  return sorted[clamped];
}

const fanOutTop10Threshold = percentileThreshold(fanOutValues, 0.10, true);
const fanInBottom25Threshold = percentileThreshold(fanInValues, 0.25, false);

function depthOfPath(filePath) {
  const parts = filePath.split('/').filter(Boolean);
  return parts.length;
}

const entryScored = [];
for (const n of nodes) {
  let score = 0;
  const fp = n.filePath || '';
  const base = path.basename(fp);

  if (n.type === 'document') {
    const depth = depthOfPath(fp);
    if (base.toLowerCase() === 'readme.md' && depth === 1) {
      score += 5;
    } else if (base.toLowerCase().endsWith('.md') && depth === 1) {
      score += 2;
    }
  } else if (n.type === 'file') {
    if (entryFilenames.has(base)) score += 3;
    const depth = depthOfPath(fp);
    if (depth <= 2) score += 1;
    if ((fanOut.get(n.id) || 0) >= fanOutTop10Threshold && fanOutTop10Threshold > 0) score += 1;
    if ((fanIn.get(n.id) || 0) <= fanInBottom25Threshold) score += 1;
  }

  if (score > 0) {
    entryScored.push({ id: n.id, score, name: n.name, summary: n.summary });
  }
}

entryScored.sort((a, b) => b.score - a.score);
const entryPointCandidates = entryScored.slice(0, 5);

// --- D: BFS from top code entry point ---
// Skip documentation nodes for BFS start; find top-scoring 'file' type candidate
function topCodeEntry() {
  for (const c of entryScored) {
    const n = nodeById.get(c.id);
    if (n && n.type === 'file') return c.id;
  }
  // fallback: any file node
  const anyFile = nodes.find(n => n.type === 'file');
  return anyFile ? anyFile.id : (nodes[0] ? nodes[0].id : null);
}

const bfsStart = topCodeEntry();

const adjacency = new Map();
for (const n of nodes) adjacency.set(n.id, []);
for (const e of validEdges) {
  if (e.type === 'imports' || e.type === 'calls') {
    adjacency.get(e.source).push(e.target);
  }
}

const bfsOrder = [];
const depthMap = {};
const byDepth = {};

if (bfsStart) {
  const visited = new Set([bfsStart]);
  const queue = [[bfsStart, 0]];
  while (queue.length > 0) {
    const [cur, d] = queue.shift();
    bfsOrder.push(cur);
    depthMap[cur] = d;
    if (!byDepth[d]) byDepth[d] = [];
    byDepth[d].push(cur);
    const neighbors = adjacency.get(cur) || [];
    for (const nb of neighbors) {
      if (!visited.has(nb)) {
        visited.add(nb);
        queue.push([nb, d + 1]);
      }
    }
  }
}

// --- E: Non-code file inventory ---
const nonCodeFiles = {
  documentation: [],
  infrastructure: [],
  data: [],
  config: []
};

for (const n of nodes) {
  if (n.type === 'document') {
    nonCodeFiles.documentation.push({ id: n.id, name: n.name, summary: n.summary });
  } else if (n.type === 'service' || n.type === 'pipeline' || n.type === 'resource') {
    nonCodeFiles.infrastructure.push({ id: n.id, name: n.name, type: n.type, summary: n.summary });
  } else if (n.type === 'table' || n.type === 'schema' || n.type === 'endpoint') {
    nonCodeFiles.data.push({ id: n.id, name: n.name, type: n.type, summary: n.summary });
  } else if (n.type === 'config') {
    nonCodeFiles.config.push({ id: n.id, name: n.name, summary: n.summary });
  }
}

// --- F: Tightly coupled clusters ---
// Build undirected adjacency for imports/calls edges to find bidirectional pairs
const edgeSet = new Set();
for (const e of validEdges) {
  if (e.type === 'imports' || e.type === 'calls') {
    edgeSet.add(e.source + '|||' + e.target);
  }
}

const bidirectionalPairs = [];
for (const e of validEdges) {
  if (e.type === 'imports' || e.type === 'calls') {
    const reverseKey = e.target + '|||' + e.source;
    if (edgeSet.has(reverseKey) && e.source < e.target) {
      bidirectionalPairs.push([e.source, e.target]);
    }
  }
}

// Union-find style clustering starting from bidirectional pairs, then expand
const clusterMap = new Map(); // node -> cluster index
const clusters = [];

for (const [a, b] of bidirectionalPairs) {
  let clusterIdx = clusterMap.has(a) ? clusterMap.get(a) : (clusterMap.has(b) ? clusterMap.get(b) : null);
  if (clusterIdx === null) {
    clusterIdx = clusters.length;
    clusters.push(new Set());
  }
  clusters[clusterIdx].add(a);
  clusters[clusterIdx].add(b);
  clusterMap.set(a, clusterIdx);
  clusterMap.set(b, clusterIdx);
}

// Expand clusters: add nodes connecting to 2+ existing members (any edge type, either direction), cap at 5
function countConnections(nodeId, clusterSet) {
  let count = 0;
  for (const e of validEdges) {
    if (e.source === nodeId && clusterSet.has(e.target)) count++;
    if (e.target === nodeId && clusterSet.has(e.source)) count++;
  }
  return count;
}

for (const clusterSet of clusters) {
  let changed = true;
  while (changed && clusterSet.size < 5) {
    changed = false;
    for (const n of nodes) {
      if (clusterSet.has(n.id)) continue;
      const conn = countConnections(n.id, clusterSet);
      if (conn >= 2) {
        clusterSet.add(n.id);
        changed = true;
        if (clusterSet.size >= 5) break;
      }
    }
  }
}

function edgeCountWithin(clusterSet) {
  let count = 0;
  for (const e of validEdges) {
    if (clusterSet.has(e.source) && clusterSet.has(e.target)) count++;
  }
  return count;
}

const clusterResults = clusters
  .map(cs => ({ nodes: [...cs], edgeCount: edgeCountWithin(cs) }))
  .filter(c => c.nodes.length >= 2)
  .sort((a, b) => b.edgeCount - a.edgeCount)
  .slice(0, 10);

// --- G: Layer list ---
const layerList = layers.map(l => ({ id: l.id, name: l.name, description: l.description }));

// --- H: Node summary index ---
const nodeSummaryIndex = {};
for (const n of nodes) {
  nodeSummaryIndex[n.id] = { name: n.name, type: n.type, summary: n.summary };
}

const result = {
  scriptCompleted: true,
  entryPointCandidates,
  fanInRanking,
  fanOutRanking,
  bfsTraversal: {
    startNode: bfsStart,
    order: bfsOrder,
    depthMap,
    byDepth
  },
  nonCodeFiles,
  clusters: clusterResults,
  layers: {
    count: layerList.length,
    list: layerList
  },
  nodeSummaryIndex,
  totalNodes: nodes.length,
  totalEdges: validEdges.length
};

try {
  fs.writeFileSync(outputPath, JSON.stringify(result, null, 2), 'utf8');
} catch (e) {
  fail('Could not write output file: ' + e.message);
}

process.exit(0);

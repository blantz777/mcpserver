#!/usr/bin/env node
'use strict';

const fs = require('fs');
const path = require('path');

function main() {
  const inputPath = process.argv[2];
  const outputPath = process.argv[3];
  if (!inputPath || !outputPath) {
    console.error('Usage: node ua-arch-analyze.js <input.json> <output.json>');
    process.exit(1);
  }

  let data;
  try {
    data = JSON.parse(fs.readFileSync(inputPath, 'utf8'));
  } catch (e) {
    console.error('Failed to read/parse input JSON: ' + e.message);
    process.exit(1);
  }

  const fileNodes = data.fileNodes || [];
  const importEdges = data.importEdges || [];
  const allEdges = data.allEdges || [];

  const nodeById = new Map();
  for (const n of fileNodes) nodeById.set(n.id, n);

  // ---- A. Directory Grouping ----
  const allPaths = fileNodes.map(n => n.filePath || '');
  function commonPrefix(paths) {
    if (paths.length === 0) return '';
    const split = paths.map(p => p.split('/'));
    let prefix = split[0].slice(0, -1); // exclude filename
    for (let i = 1; i < split.length; i++) {
      const cur = split[i].slice(0, -1);
      let j = 0;
      while (j < prefix.length && j < cur.length && prefix[j] === cur[j]) j++;
      prefix = prefix.slice(0, j);
      if (prefix.length === 0) break;
    }
    return prefix.length ? prefix.join('/') + '/' : '';
  }
  const prefix = commonPrefix(allPaths);

  function groupForFile(n) {
    const p = n.filePath || '';
    let rest = p;
    if (prefix && p.startsWith(prefix)) {
      rest = p.slice(prefix.length);
    }
    const segs = rest.split('/');
    if (segs.length > 1) {
      return segs[0];
    }
    // flat file directly under prefix (or root) - if no subdirs at all, fall back to first segment of full path
    if (!prefix) {
      const fullSegs = p.split('/');
      if (fullSegs.length > 1) return fullSegs[0];
      return 'root';
    }
    return 'root';
  }

  const directoryGroups = {};
  for (const n of fileNodes) {
    const g = groupForFile(n);
    if (!directoryGroups[g]) directoryGroups[g] = [];
    directoryGroups[g].push(n.id);
  }

  // ---- B. Node Type Grouping ----
  const nodeTypeGroups = {};
  for (const n of fileNodes) {
    const t = n.type || 'file';
    if (!nodeTypeGroups[t]) nodeTypeGroups[t] = [];
    nodeTypeGroups[t].push(n.id);
  }

  // ---- C. Import Adjacency Matrix ----
  const fanOut = {};
  const fanIn = {};
  for (const n of fileNodes) { fanOut[n.id] = 0; fanIn[n.id] = 0; }
  const adjacency = {};
  for (const e of importEdges) {
    if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
    fanOut[e.source] = (fanOut[e.source] || 0) + 1;
    fanIn[e.target] = (fanIn[e.target] || 0) + 1;
    if (!adjacency[e.source]) adjacency[e.source] = [];
    adjacency[e.source].push(e.target);
  }

  const idToGroup = {};
  for (const [g, ids] of Object.entries(directoryGroups)) {
    for (const id of ids) idToGroup[id] = g;
  }

  // ---- E. Inter-Group Import Frequency & F. Intra-Group Density ----
  const interGroupCounts = {}; // "from|to" -> count
  const intraGroupInternal = {};
  const intraGroupTotal = {};
  for (const g of Object.keys(directoryGroups)) {
    intraGroupInternal[g] = 0;
    intraGroupTotal[g] = 0;
  }
  for (const e of importEdges) {
    if (!nodeById.has(e.source) || !nodeById.has(e.target)) continue;
    const gFrom = idToGroup[e.source];
    const gTo = idToGroup[e.target];
    if (!gFrom || !gTo) continue;
    if (gFrom === gTo) {
      intraGroupInternal[gFrom] = (intraGroupInternal[gFrom] || 0) + 1;
      intraGroupTotal[gFrom] = (intraGroupTotal[gFrom] || 0) + 1;
    } else {
      const key = gFrom + '|' + gTo;
      interGroupCounts[key] = (interGroupCounts[key] || 0) + 1;
      intraGroupTotal[gFrom] = (intraGroupTotal[gFrom] || 0) + 1;
      intraGroupTotal[gTo] = (intraGroupTotal[gTo] || 0) + 1;
    }
  }

  const interGroupImports = Object.entries(interGroupCounts).map(([k, v]) => {
    const [from, to] = k.split('|');
    return { from, to, count: v };
  });

  const intraGroupDensity = {};
  for (const g of Object.keys(directoryGroups)) {
    const internal = intraGroupInternal[g] || 0;
    const total = intraGroupTotal[g] || 0;
    intraGroupDensity[g] = {
      internalEdges: internal,
      totalEdges: total,
      density: total > 0 ? +(internal / total).toFixed(3) : 0
    };
  }

  // ---- D. Cross-Category Dependency Analysis ----
  const crossCategoryCounts = {}; // "fromType|toType|edgeType" -> count
  function typeOfId(id) {
    if (nodeById.has(id)) return nodeById.get(id).type;
    // parse prefix before first ':'
    const idx = id.indexOf(':');
    if (idx > -1) return id.slice(0, idx);
    return 'unknown';
  }
  for (const e of allEdges) {
    const fromType = typeOfId(e.source);
    const toType = typeOfId(e.target);
    if (fromType === toType) continue; // focus on cross-category
    const key = fromType + '|' + toType + '|' + e.type;
    crossCategoryCounts[key] = (crossCategoryCounts[key] || 0) + 1;
  }
  const crossCategoryEdges = Object.entries(crossCategoryCounts).map(([k, v]) => {
    const [fromType, toType, edgeType] = k.split('|');
    return { fromType, toType, edgeType, count: v };
  });

  // ---- G. Directory Pattern Matching ----
  const patternMap = {
    routes: 'api', api: 'api', controllers: 'api', endpoints: 'api', handlers: 'api',
    services: 'service', core: 'service', lib: 'service', domain: 'service', logic: 'service',
    models: 'data', db: 'data', data: 'data', persistence: 'data', repository: 'data', entities: 'data',
    components: 'ui', views: 'ui', pages: 'ui', ui: 'ui', layouts: 'ui', screens: 'ui',
    middleware: 'middleware', plugins: 'middleware', interceptors: 'middleware', guards: 'middleware',
    utils: 'utility', helpers: 'utility', common: 'utility', shared: 'utility', tools: 'utility',
    config: 'config', constants: 'config', env: 'config', settings: 'config',
    '__tests__': 'test', test: 'test', tests: 'test', spec: 'test', specs: 'test',
    types: 'types', interfaces: 'types', schemas: 'types', contracts: 'types', dtos: 'types',
    hooks: 'hooks',
    store: 'state', state: 'state', reducers: 'state', actions: 'state', slices: 'state',
    assets: 'assets', static: 'assets', public: 'assets',
    migrations: 'data',
    management: 'config', commands: 'config',
    templatetags: 'utility',
    signals: 'service',
    serializers: 'api',
    cmd: 'entry',
    internal: 'service',
    pkg: 'utility',
    controller: 'api',
    routers: 'api',
    composables: 'service',
    blueprints: 'api',
    mailers: 'service', jobs: 'service', channels: 'service',
    bin: 'entry',
    docs: 'documentation', documentation: 'documentation', wiki: 'documentation',
    deploy: 'infrastructure', deployment: 'infrastructure', infra: 'infrastructure', infrastructure: 'infrastructure',
    k8s: 'infrastructure', kubernetes: 'infrastructure', helm: 'infrastructure', charts: 'infrastructure',
    terraform: 'infrastructure', tf: 'infrastructure',
    docker: 'infrastructure',
    sql: 'data', database: 'data', schema: 'data',
    '.github': 'ci-cd', '.gitlab': 'ci-cd', '.circleci': 'ci-cd',
    service: 'service',
    java: null // placeholder, handled below with special-case
  };

  const patternMatches = {};
  for (const g of Object.keys(directoryGroups)) {
    const lower = g.toLowerCase();
    if (Object.prototype.hasOwnProperty.call(patternMap, lower) && patternMap[lower]) {
      patternMatches[g] = patternMap[lower];
    }
  }
  // Special: java main/test source roots handled at file-path level, not directory-group level here.

  // ---- File-level pattern flags ----
  const fileLevelFlags = {};
  for (const n of fileNodes) {
    const p = n.filePath || '';
    const base = path.basename(p);
    const flags = [];
    if (/\.test\.|\.spec\.|(^|\/)test_.*\.py$|_test\.go$|Test\.java$|_spec\.rb$|Test\.php$|Tests\.cs$/.test(p)) flags.push('test');
    if (/\.d\.ts$/.test(base)) flags.push('types');
    if (base === 'index.ts' || base === 'index.js' || base === '__init__.py') flags.push('entry');
    if (base === 'manage.py') flags.push('entry');
    if (base === 'wsgi.py' || base === 'asgi.py') flags.push('config');
    if (/^main\.go$/.test(base) && /cmd\//.test(p)) flags.push('entry');
    if ((base === 'main.rs' || base === 'lib.rs') && /^src\//.test(p)) flags.push('entry');
    if (base === 'Application.java' || base === 'Program.cs') flags.push('entry');
    if (base === 'config.ru') flags.push('entry');
    if (['Cargo.toml', 'go.mod', 'Gemfile', 'pom.xml', 'build.gradle', 'composer.json'].includes(base)) flags.push('config');
    if (/^Dockerfile/.test(base) || /^docker-compose\./.test(base)) flags.push('infrastructure');
    if (/\.tf$|\.tfvars$/.test(base)) flags.push('infrastructure');
    if (/^\.github\/workflows\//.test(p) || base === '.gitlab-ci.yml' || base === 'Jenkinsfile') flags.push('ci-cd');
    if (/\.sql$/.test(base)) flags.push('data');
    if (/\.graphql$|\.gql$|\.proto$/.test(base)) flags.push('types');
    if (/\.md$|\.rst$/.test(base)) flags.push('documentation');
    if (base === 'Makefile') flags.push('infrastructure');
    if (p.startsWith('src/main/java')) flags.push('java-main');
    if (p.startsWith('src/test/java')) flags.push('java-test');
    if (flags.length) fileLevelFlags[n.id] = flags;
  }

  // ---- H. Deployment Topology Detection ----
  const infraFiles = [];
  let hasDockerfile = false, hasCompose = false, hasK8s = false, hasTerraform = false, hasCI = false;
  for (const n of fileNodes) {
    const p = n.filePath || '';
    const base = path.basename(p);
    if (/^Dockerfile/.test(base)) { hasDockerfile = true; infraFiles.push(p); }
    if (/^docker-compose\./.test(base)) { hasCompose = true; infraFiles.push(p); }
    if (/\.tf$|\.tfvars$/.test(base)) { hasTerraform = true; infraFiles.push(p); }
    if (/^\.github\/workflows\//.test(p) || base === '.gitlab-ci.yml' || base === 'Jenkinsfile') { hasCI = true; infraFiles.push(p); }
    if (/k8s|kubernetes|helm/.test(p.toLowerCase())) { hasK8s = true; infraFiles.push(p); }
  }
  const deploymentTopology = {
    hasDockerfile, hasCompose, hasK8s, hasTerraform, hasCI,
    infraFiles: Array.from(new Set(infraFiles))
  };

  // ---- I. Data Pipeline Detection ----
  const schemaFiles = [];
  const migrationFiles = [];
  const dataModelFiles = [];
  const apiHandlerFiles = [];
  for (const n of fileNodes) {
    const p = n.filePath || '';
    if (/\.sql$/.test(p) || /\.graphql$|\.gql$|\.proto$/.test(p)) schemaFiles.push(p);
    if (/migrations\//.test(p)) migrationFiles.push(p);
    const g = idToGroup[n.id];
    if (patternMatches[g] === 'data') dataModelFiles.push(p);
    if (patternMatches[g] === 'api') apiHandlerFiles.push(p);
  }
  const dataPipeline = { schemaFiles, migrationFiles, dataModelFiles, apiHandlerFiles };

  // ---- J. Documentation Coverage ----
  const docFilePaths = (nodeTypeGroups['document'] || []).map(id => nodeById.get(id).filePath);
  let groupsWithDocs = 0;
  const undocumentedGroups = [];
  for (const g of Object.keys(directoryGroups)) {
    const hasDoc = docFilePaths.some(dp => dp.toLowerCase().includes(g.toLowerCase()) || dp.toUpperCase().includes('README'));
    // simplistic: a group "has docs" if any doc file path contains the group name, OR if a README sits at repo root (weak signal, counted once)
    const specific = docFilePaths.some(dp => dp.toLowerCase().includes('/' + g.toLowerCase() + '/') || dp.toLowerCase().startsWith(g.toLowerCase() + '/'));
    if (specific) {
      groupsWithDocs++;
    } else {
      undocumentedGroups.push(g);
    }
  }
  const totalGroups = Object.keys(directoryGroups).length;
  const docCoverage = {
    groupsWithDocs,
    totalGroups,
    coverageRatio: totalGroups > 0 ? +(groupsWithDocs / totalGroups).toFixed(3) : 0,
    undocumentedGroups
  };

  // ---- K. Dependency Direction ----
  const dependencyDirection = [];
  const seenPairs = new Set();
  for (const { from, to, count } of interGroupImports) {
    const reverseKey = to + '|' + from;
    const forwardKey = from + '|' + to;
    if (seenPairs.has(forwardKey) || seenPairs.has(reverseKey)) continue;
    const reverseCount = interGroupCounts[reverseKey] || 0;
    if (count > reverseCount) {
      dependencyDirection.push({ dependent: from, dependsOn: to });
    } else if (reverseCount > count) {
      dependencyDirection.push({ dependent: to, dependsOn: from });
    }
    seenPairs.add(forwardKey);
    seenPairs.add(reverseKey);
  }

  // ---- File Stats ----
  const filesPerGroup = {};
  for (const [g, ids] of Object.entries(directoryGroups)) filesPerGroup[g] = ids.length;
  const nodeTypeCounts = {};
  for (const [t, ids] of Object.entries(nodeTypeGroups)) nodeTypeCounts[t] = ids.length;

  const result = {
    scriptCompleted: true,
    commonPrefix: prefix,
    directoryGroups,
    nodeTypeGroups,
    crossCategoryEdges,
    interGroupImports,
    intraGroupDensity,
    patternMatches,
    fileLevelFlags,
    deploymentTopology,
    dataPipeline,
    docCoverage,
    dependencyDirection,
    fileStats: {
      totalFileNodes: fileNodes.length,
      filesPerGroup,
      nodeTypeCounts
    },
    fileFanIn: fanIn,
    fileFanOut: fanOut
  };

  try {
    fs.writeFileSync(outputPath, JSON.stringify(result, null, 2));
  } catch (e) {
    console.error('Failed to write output JSON: ' + e.message);
    process.exit(1);
  }

  process.exit(0);
}

main();

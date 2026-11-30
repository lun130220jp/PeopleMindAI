#!/usr/bin/env node
// Cross-platform mode switching. No shell expansion; never print resolved Compose environment.
import fs from 'node:fs';
import path from 'node:path';
import net from 'node:net';
import crypto from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const STATE_DIR = path.join(ROOT, '.dev');
const STATE_FILE = path.join(STATE_DIR, 'mode.json');
const BASE = ['compose.yaml', 'compose.runtime.yaml'];
const HOST_OLLAMA_URL = 'http://127.0.0.1:11434';
class DevError extends Error {}

export function localServices(value) {
  const services = [...new Set(value.split(',').map(s => s.trim()).filter(Boolean))].sort();
  if (!services.length || services.some(s => !['backend', 'frontend', 'ollama'].includes(s))) {
    throw new DevError('LOCAL must be a comma-separated selection of backend, frontend, ollama');
  }
  return services;
}

export function modePlan(local) {
  return {
    local,
    files: [...BASE, ...(local.length ? ['compose.dev.yaml'] : []),
      ...(local.includes('ollama') ? ['compose.dev-ollama.yaml'] : []),
      ...(local.includes('backend') ? ['compose.dev-backend.yaml'] : [])],
    infrastructure: ['postgres', 'qdrant', ...(!local.includes('ollama') ? ['ollama'] : [])],
    services: ['backend', 'agent-service', 'agent-worker', 'n8n',
      ...(!local.includes('frontend') ? ['frontend'] : []),
      ...(local.length ? ['dev-gateway'] : [])],
  };
}

function command(args, { capture = false, input, allowFailure = false } = {}) {
  const result = spawnSync('docker', args, {
    cwd: ROOT, env: { ...process.env,
      PM_RUNTIME_UID: String(process.getuid?.() || 1000),
      PM_RUNTIME_GID: String(process.getgid?.() || 1000) },
    encoding: 'utf8', input,
    stdio: input !== undefined || capture ? ['pipe', 'pipe', 'pipe'] : 'inherit',
    maxBuffer: 32 * 1024 * 1024,
  });
  if (result.error || result.status !== 0) {
    // Captured output may include secrets in resolved configuration: never echo it.
    if (!allowFailure) throw new DevError(`Docker command failed (${args[0]} ${args[1] ?? ''}); check Docker Desktop and service logs`);
    return null;
  }
  return result.stdout ?? '';
}

function compose(plan, args, options) {
  return command(['compose', ...plan.files.flatMap(file => ['-f', file]), ...args], options);
}

function configuration(plan) {
  return JSON.parse(compose(plan, ['config', '--format', 'json'], { capture: true }));
}

export function hostEnvironment(environment, root, local = []) {
  // Input is the backend's existing Compose allow-list, never the whole .env.
  return { ...environment,
    DB_HOST: '127.0.0.1', DB_PORT: '5432', QDRANT_HOST: '127.0.0.1', QDRANT_GRPC_PORT: '6334',
    OLLAMA_BASE_URL: local.includes('ollama') ? HOST_OLLAMA_URL : 'http://127.0.0.1:11435',
    RERANKER_BASE_URL: 'http://127.0.0.1:8000',
    N8N_BASE_URL: 'http://127.0.0.1:5678', BACKEND_PORT: '8080', FLYWAY_ENABLED: 'false',
    DEMO_SEED_ENABLED: 'false', FILE_STORAGE_PATH: path.join(root, 'storage').replaceAll('\\', '/'),
    JWT_PRIVATE_KEY_PATH: path.join(root, 'secrets/jwt_private.pem').replaceAll('\\', '/'),
    JWT_PUBLIC_KEY_PATH: path.join(root, 'secrets/jwt_public.pem').replaceAll('\\', '/'),
    DEMO_DATA_PATH: path.join(root, 'data').replaceAll('\\', '/'),
    DEMO_CREDENTIALS_PATH: path.join(root, 'secrets/demo-credentials.txt').replaceAll('\\', '/'),
  };
}

export async function checkLocalOllama(environment, baseUrl = HOST_OLLAMA_URL) {
  let models;
  try {
    const response = await fetch(new URL('/api/tags', baseUrl), {
      signal: AbortSignal.timeout(5000), redirect: 'error',
    });
    if (!response.ok) throw new Error();
    ({ models } = await response.json());
    if (!Array.isArray(models) || models.some(model => typeof model?.name !== 'string')) throw new Error();
  } catch {
    throw new DevError('Native Ollama is unavailable at 127.0.0.1:11434. Start Ollama on the host, then retry; no services have been stopped');
  }
  const missing = [...new Set([environment.LOCAL_CHAT_MODEL, environment.LOCAL_EMBEDDING_MODEL])]
    .filter(name => !models.some(model => model.name === name));
  if (missing.length) {
    throw new DevError(`Native Ollama is missing configured models: ${missing.join(', ')}. Run ollama pull for each on the host, then retry; Docker model volumes are separate`);
  }
}

export function dotenv(environment) {
  return Object.entries(environment).map(([key, value]) => {
    if (!/^[A-Z][A-Z0-9_]*$/.test(key) || /[\r\n\0]/.test(String(value))) {
      throw new DevError('Unsupported environment variable encoding');
    }
    // Java envFile supports quoted values; generated secrets have no literal newlines.
    return `${key}=${JSON.stringify(String(value ?? ''))}`;
  }).join('\n') + '\n';
}

function privateWrite(file, content) {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  fs.writeFileSync(file, content, { mode: 0o600 });
  fs.chmodSync(file, 0o600);
}

function reachable(port) {
  return new Promise(resolve => {
    const socket = net.createConnection({ host: '127.0.0.1', port });
    socket.setTimeout(700);
    socket.once('connect', () => { socket.destroy(); resolve(true); });
    socket.once('error', () => resolve(false));
    socket.once('timeout', () => { socket.destroy(); resolve(false); });
  });
}

function hash(file) {
  return crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
}

export function documentFiles(directory, relative = '') {
  if (!fs.existsSync(directory)) return [];
  if (fs.lstatSync(directory).isSymbolicLink()) throw new DevError('Document storage must not contain symbolic links');
  return fs.readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
    if (entry.isSymbolicLink()) throw new DevError('Document storage must not contain symbolic links');
    const name = path.join(relative, entry.name);
    return entry.isDirectory() ? documentFiles(path.join(directory, entry.name), name) : [name];
  });
}

export function mergeDocuments(source, destination) {
  const files = documentFiles(source);
  documentFiles(destination); // Reject symlink parents before copying any files.
  for (const file of files) {
    const existing = path.join(destination, file);
    if (fs.existsSync(existing) && hash(path.join(source, file)) !== hash(existing)) {
      throw new DevError('Document copies conflict. Originals are preserved; reconcile storage and the exported .dev copy before retrying');
    }
  }
  for (const file of files) {
    const target = path.join(destination, file);
    if (!fs.existsSync(target)) {
      fs.mkdirSync(path.dirname(target), { recursive: true });
      fs.copyFileSync(path.join(source, file), target, fs.constants.COPYFILE_EXCL);
    }
  }
}

function prepareStorage(baseConfig) {
  const marker = path.join(STATE_DIR, 'storage-initialized');
  const destination = path.join(ROOT, 'storage');
  if (fs.existsSync(marker)) {
    if (!fs.existsSync(destination)) throw new DevError('Managed storage is missing; restore it before starting services');
    return;
  }
  const volume = baseConfig.volumes.document_storage.name;
  const exists = command(['volume', 'inspect', volume], { capture: true, allowFailure: true }) !== null;
  const staging = path.join(STATE_DIR, 'volume-documents');
  fs.mkdirSync(staging, { recursive: true });
  if (exists) {
    // Named helper is removed in finally; its source volume is read-only and never removed.
    const helper = `peoplemind-storage-export-${process.pid}`;
    command(['create', '--name', helper, '--network', 'none', '--entrypoint', '/bin/true',
      '--mount', `type=volume,source=${volume},target=/documents,readonly`,
      baseConfig.services.backend.image], { capture: true });
    try {
      command(['cp', `${helper}:/documents/.`, staging]);
    } finally {
      command(['rm', helper], { capture: true });
    }
  }
  mergeDocuments(staging, destination);
  fs.mkdirSync(destination, { recursive: true });
  privateWrite(marker, 'Shared host storage initialized; original Docker volume retained.\n');
}

function readState() {
  return fs.existsSync(STATE_FILE) ? JSON.parse(fs.readFileSync(STATE_FILE, 'utf8')) : null;
}

async function status() {
  const state = readState();
  console.log(state ? `Managed mode: ${state.local.length ? 'local ' + state.local.join(',') : 'all Docker'}` : 'No managed mode selected');
  console.log('Note: direct Docker commands may change this mode; inspect the live services below.');
  compose(state ? modePlan(state.local) : modePlan([]), ['ps', '-a', '--format', 'table {{.Service}}\t{{.Status}}\t{{.Ports}}']);
  console.log(`Host Java :8080 ${await reachable(8080) ? 'reachable' : 'not listening'}`);
  if (state?.local.includes('ollama')) console.log(`Host Ollama :11434 ${await reachable(11434) ? 'reachable' : 'not listening'}`);
  if (state?.local.length) console.log('Vite API proxy: http://127.0.0.1:18080');
}

async function switchMode(local, build) {
  const plan = modePlan(local);
  // Resolve base credentials before the local relay intentionally clears them.
  const baseConfig = configuration({ files: ['compose.yaml'] });
  configuration(plan); // Validate every tag, reference and merge before stopping anything.
  if (local.includes('ollama')) await checkLocalOllama(baseConfig.services.backend.environment);
  if (!local.includes('backend') && await reachable(8080)) {
    throw new DevError('Port 8080 is active. Stop the VS Code Java process before switching to Docker backend');
  }
  if (!fs.existsSync(path.join(STATE_DIR, 'storage-initialized')) && await reachable(8080)) {
    throw new DevError('First switch copies documents. Stop VS Code Java before the first switch, then restart it with backend/.env.dev');
  }
  fs.mkdirSync(STATE_DIR, { recursive: true });
  console.log('Stopping job worker and Docker backend before switching; database volumes are retained.');
  compose(plan, ['stop', 'agent-worker', 'backend']);
  // Use the base model: the native overlay excludes Ollama from the active services.
  if (local.includes('ollama')) compose({ files: BASE }, ['stop', 'ollama']);
  prepareStorage(baseConfig);
  if (local.includes('backend')) {
    privateWrite(path.join(ROOT, 'backend/.env.dev'), dotenv(hostEnvironment(baseConfig.services.backend.environment, ROOT, local)));
  }
  // Remove the previous mode's front door if it is not selected now.
  if (local.includes('frontend')) compose(plan, ['stop', 'frontend']);
  if (!local.length) {
    compose(modePlan(['frontend']), ['stop', 'dev-gateway'], { capture: true, allowFailure: true });
  }
  compose(plan, ['up', '-d', '--wait', '--wait-timeout', '180', '--no-deps', ...plan.infrastructure]);
  if (build) {
    // Local Java still needs a freshly built backend image for backend-migrate.
    const targets = ['agent-service', 'backend', 'frontend'];
    // Build from the base configuration: backend is a relay only in the local overlay.
    compose({ files: ['compose.yaml'] }, ['build', ...targets]);
  }
  compose(plan, ['up', '--no-deps', '--exit-code-from', 'backend-migrate', 'backend-migrate']);
  if (!local.includes('backend')) {
    compose(plan, ['up', '-d', '--wait', '--wait-timeout', '300', '--no-deps', 'backend']);
  } else {
    compose(plan, ['up', '-d', '--no-deps', 'backend']);
  }
  // Keep backend out of this set: Compose may enforce health ordering between
  // explicitly selected services even with --no-deps. IDE startup happens later.
  compose(plan, ['up', '-d', '--no-deps', ...plan.services.filter(name => name !== 'backend')]);
  compose(plan, ['up', '-d', '--wait', '--wait-timeout', '180', '--no-deps', 'n8n']);
  const repaired = JSON.parse(compose(plan, ['exec', '-T', 'n8n', 'node'], {
    capture: true, input: fs.readFileSync(path.join(ROOT, 'scripts/dev/normalize-n8n.cjs'), 'utf8'),
  }).trim());
  if (repaired.blocked) {
    throw new DevError('n8n callback migration found unpublished edits. Restore the three callback URLs to http://backend:8080 in the n8n editor, review/publish deliberately, then retry');
  }
  if (repaired.changed) {
    console.log(`Restored ${repaired.changed} n8n workflow callback(s) to backend:8080; restarting n8n.`);
    compose(plan, ['restart', 'n8n']);
  }
  privateWrite(STATE_FILE, JSON.stringify({ local, updated: new Date().toISOString() }) + '\n');
  console.log(`Mode selected: ${local.length ? 'local ' + local.join(',') : 'all Docker'}`);
  if (local.includes('backend')) console.log('Start Java with VS Code F5 (envFile: backend/.env.dev). Relay stays unhealthy until Java readiness succeeds.');
  if (local.includes('frontend')) console.log('Start frontend: cd frontend && npm run dev (API proxy uses :18080).');
  if (local.includes('ollama')) console.log('Using native Ollama on host :11434. Run ollama ps during inference to check GPU use. Native Ollama is managed separately from make down.');
  if (!local.includes('frontend')) console.log('Frontend: http://localhost:' + (baseConfig.services.frontend.ports[0].published));
  console.log('Shared documents: storage/; original named volume remains as a pre-switch backup.');
}

export async function main(args) {
  const action = args[0] ?? 'status';
  if (action === 'status') return status();
  if (action === 'down') {
    const state = readState();
    return compose(state ? modePlan(state.local) : modePlan([]), ['down', '--remove-orphans']);
  }
  if (!['docker', 'local'].includes(action)) throw new DevError('Usage: node scripts/dev.mjs docker|local --local backend,frontend,ollama|status|down [--build] [--plan]');
  const index = args.indexOf('--local');
  const local = action === 'docker' ? [] : localServices(index < 0 ? '' : (args[index + 1] ?? ''));
  if (args.includes('--plan')) return console.log(JSON.stringify(modePlan(local), null, 2));
  fs.mkdirSync(STATE_DIR, { recursive: true });
  const lock = path.join(STATE_DIR, 'switch.lock');
  let handle;
  try {
    handle = fs.openSync(lock, 'wx', 0o600);
  } catch {
    throw new DevError('Another mode switch is active. If a previous process crashed, verify it has stopped before removing .dev/switch.lock');
  }
  try {
    fs.writeFileSync(handle, String(process.pid));
    await switchMode(local, args.includes('--build'));
  } finally {
    fs.closeSync(handle);
    fs.unlinkSync(lock);
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).catch(error => {
    // Errors from filesystem APIs may contain private input. Print only our controlled messages.
    console.error(error instanceof DevError ? error.message : 'Mode switch failed. Previous data is retained. Run dev-status and inspect service logs.');
    process.exitCode = 1;
  });
}

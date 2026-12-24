'use strict';
// Provisions the throw-away MeshCentral stand of the live acceptance workflow through the
// server's own control websocket (the same channel the web UI and meshctrl use). It never
// prints credentials: they are read from a private file and sent only in the auth header.
//
//   node provision.cjs groups   <mc-dir> <state-dir>   create the device groups and SSH nodes, write the agent .msh
//   node provision.cjs agent    <mc-dir> <state-dir>   wait until the Linux agent is online, record its node
const fs = require('fs');
const path = require('path');

const [command, mcDir, stateDir] = process.argv.slice(2);
const SERVER = 'wss://127.0.0.1:19856/control.ashx';
const AGENT_GROUP = 'Live acceptance agents';
const SSH_GROUP = 'Live acceptance SSH';
const SSH_SHELL = 'ssh-shell';
const clipboard = process.env.LIVE_SUITE === 'clipboard-x11';
const pkg = path.join(mcDir, 'node_modules', 'meshcentral');
const WebSocket = require(require.resolve('ws', { paths: [pkg] }));

const readJson = file => JSON.parse(fs.readFileSync(path.join(stateDir, file), 'utf8'));
const writeJson = (file, value) => fs.writeFileSync(path.join(stateDir, file), JSON.stringify(value, null, 2) + '\n', { mode: 0o600 });
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));

// One authenticated control session with request/response matching by action or responseid.
function session(secrets = readJson('secrets.json')) {
  const auth = [secrets.username, secrets.password].map(s => Buffer.from(s).toString('base64')).join(',');
  const ws = new WebSocket(SERVER, { rejectUnauthorized: false, headers: { 'x-meshauth': auth } });
  const waiters = [];
  let closed = null;
  ws.on('message', bytes => {
    let message;
    try { message = JSON.parse(bytes.toString()); } catch (ex) { return; }
    if (message.action === 'close') closed = Error('Server closed the control session: ' + (message.cause || 'unknown'));
    for (const waiter of waiters.slice()) {
      if (waiter.match(message)) { waiters.splice(waiters.indexOf(waiter), 1); clearTimeout(waiter.timer); waiter.resolve(message); }
    }
  });
  ws.on('close', () => { closed = closed || Error('Control session closed'); for (const w of waiters.splice(0)) { clearTimeout(w.timer); w.reject(closed); } });
  ws.on('error', () => { closed = Error('Control session failed'); });
  function wait(match, timeout = 30000) {
    if (closed) return Promise.reject(closed);
    return new Promise((resolve, reject) => {
      const waiter = { match, resolve, reject, timer: setTimeout(() => { waiters.splice(waiters.indexOf(waiter), 1); reject(Error('Timed out waiting for the server')); }, timeout) };
      waiters.push(waiter);
    });
  }
  let next = 1;
  async function call(request, action = request.action) {
    const responseid = 'provision-' + (next++);
    const reply = wait(m => m.action === action && m.responseid === responseid);
    ws.send(JSON.stringify({ ...request, responseid }));
    return reply;
  }
  async function query(action, extra = {}) {
    const reply = wait(m => m.action === action);
    ws.send(JSON.stringify({ action, ...extra }));
    return reply;
  }
  const ready = wait(m => m.action === 'userinfo', 30000);
  return { ws, ready, call, query, close: () => ws.close() };
}

async function meshesByName(s) {
  const reply = await s.query('meshes');
  return Object.fromEntries(reply.meshes.map(m => [m.name, m]));
}

async function nodes(s) {
  const reply = await s.query('nodes');
  // The ordinary nodes response groups arrays by mesh ID and may omit it inside each node.
  // Preserve the grouping, exactly as the Android control parser does.
  if (Array.isArray(reply.nodes)) return reply.nodes;
  return Object.entries(reply.nodes).flatMap(([meshId, values]) =>
    (Array.isArray(values) ? values : [values]).map(node => ({ ...node, meshid: node.meshid || meshId })));
}

async function groups() {
  const s = session();
  try {
    await s.ready;
    const groups = clipboard ? [[AGENT_GROUP, 2]] : [[AGENT_GROUP, 2], [SSH_GROUP, 3]];
    for (const [name, type] of groups) {
      const reply = await s.call({ action: 'createmesh', meshname: name, meshtype: type, desc: 'Synthetic live acceptance stand' });
      if (reply.result !== 'ok') throw Error('createmesh failed: ' + reply.result);
    }
    if (clipboard) {
      const meshes = await meshesByName(s);
      writeJson('groups.json', { agentMeshId: meshes[AGENT_GROUP]._id });
      enroll(meshes);
      return;
    }
    let meshes = {};
    for (let attempt = 0; attempt < 20 && !(meshes[AGENT_GROUP] && meshes[SSH_GROUP]); attempt++) {
      if (attempt) await sleep(500);
      meshes = await meshesByName(s);
    }
    if (!meshes[AGENT_GROUP] || !meshes[SSH_GROUP]) throw Error('Created device groups are not visible');
    for (const name of [SSH_SHELL]) {
      // Type 6 is a Linux local device; the server reaches it directly on 127.0.0.1:22.
      const reply = await s.call({ action: 'addlocaldevice', meshid: meshes[SSH_GROUP]._id, devicename: name, hostname: '127.0.0.1', type: 6 });
      if (reply.result !== 'ok') throw Error('addlocaldevice failed: ' + reply.result);
    }
    let sshNodes = [];
    for (let attempt = 0; attempt < 20 && sshNodes.length < 1; attempt++) {
      if (attempt) await sleep(500);
      sshNodes = (await nodes(s)).filter(n => n.meshid === meshes[SSH_GROUP]._id);
    }
    const byName = name => {
      const found = sshNodes.filter(n => n.name === name);
      if (found.length !== 1) throw Error('Expected one SSH node named ' + name);
      return found[0]._id;
    };
    writeJson('groups.json', {
      agentMeshId: meshes[AGENT_GROUP]._id,
      sshMeshId: meshes[SSH_GROUP]._id,
      sshShellNodeId: byName(SSH_SHELL),
    });

    enroll(meshes);
    console.log('Created the agent and SSH device groups and one local SSH device.');
  } finally { s.close(); }
}

function enroll(meshes) {
    // Agent enrollment settings, built as MeshCentral's own meshsettings handler does: the agent
    // authenticates the server by the SHA-384 hash of its agent certificate's public key.
    const certOps = require(path.join(pkg, 'certoperations.js')).CertificateOperations();
    const cert = fs.readFileSync(path.join(mcDir, 'meshcentral-data', 'agentserver-cert-public.crt'), 'utf8');
    const serverId = certOps.getPublicKeyHash(cert).toUpperCase();
    const meshId = meshes[AGENT_GROUP]._id.split('/')[2];
    const meshHex = Buffer.from(meshId.replace(/@/g, '+').replace(/\$/g, '/'), 'base64').toString('hex').toUpperCase();
    fs.mkdirSync(path.join(stateDir, 'agent'), { recursive: true, mode: 0o700 });
    fs.writeFileSync(path.join(stateDir, 'agent', 'meshagent.msh'),
      `MeshName=${AGENT_GROUP}\nMeshType=2\nMeshID=0x${meshHex}\nServerID=${serverId}\nMeshServer=wss://127.0.0.1:19856/agent.ashx\n`, { mode: 0o600 });
}

async function agent(x11 = false) {
  const { agentMeshId } = readJson('groups.json');
  const s = session();
  try {
    await s.ready;
    for (let attempt = 0; attempt < 90; attempt++) {
      const online = (await nodes(s)).filter(n => n.meshid === agentMeshId && (n.conn & 1));
      // Enrollment can precede coreinfo. Keep using the normal readiness deadline.
      const requireCore = process.env.MESH_VERSION === '1.3.3';
      const info = online[0]?.agent;
      const coreReady = Number.isInteger(info?.ver) && info.ver >= 0 && typeof info.core === 'string' &&
        /^(?:[A-Z][a-z]{2}  ?[0-9]{1,2} [0-9]{4}, -?[0-9]{1,10}|MeshCore v[0-9]+)$/.test(info?.core);
      if (online.length === 1 && (!requireCore || coreReady)) {
        const node = online[0];
        if (x11) {
          if (!clipboard || !requireCore || node._id !== readJson('agent.json').agentNodeId) {
            throw Error('Unexpected X11 agent');
          }
          console.log(`X11 Linux Agent reported version ${info.ver}, core ${info.core}.`);
          return;
        }
        if (requireCore) console.log(`Linux Agent reported version ${info.ver}, core ${info.core}.`);
        writeJson('agent.json', {
          agentNodeId: node._id,
          agentName: node.name,
          agentTypeId: node.agent && node.agent.id,
          agentVersion: node.agent && node.agent.ver,
          agentCore: node.agent && node.agent.core,
          osdesc: node.osdesc || null,
        });
        console.log('Linux agent is online.');
        return;
      }
      if (online.length > 1) throw Error('More than one agent joined the agent group');
      if (clipboard) throw Error('Expected the control agent online with required version information after the Android build');
      await sleep(2000);
    }
    throw Error('The Linux agent did not come online within 3 minutes');
  } finally { s.close(); }
}

// Stand preflight, independent of the app: the SSH account logs in with their passwords on the
// address MeshCentral uses, the shell account runs python3 and can write the test directory, and
// verifies the normal SFTP subsystem. Uses MeshCentral's own ssh2.
async function sshCheck() {
  const { Client } = require(require.resolve('ssh2', { paths: [path.join(mcDir, 'node_modules')] }));
  const config = readJson('fixture-config.json');
  const connect = (username, password) => new Promise((resolve, reject) => {
    const client = new Client();
    const timer = setTimeout(() => { client.end(); reject(Error('SSH login timed out for ' + username)); }, 20000);
    client.on('ready', () => { clearTimeout(timer); resolve(client); });
    client.on('error', () => { clearTimeout(timer); reject(Error('SSH login failed for ' + username)); });
    client.connect({ host: '127.0.0.1', port: 22, username, password, tryKeyboard: false, agent: undefined });
  });
  const shell = await connect(config.liveFixture.sshUsername, config.liveFixture.sshPassword);
  try {
    const output = await new Promise((resolve, reject) => {
      shell.exec("python3 -c 'print(40 + 2)' && test -w /tmp/mesh-fixture", (err, stream) => {
        if (err) return reject(Error('SSH exec failed'));
        let text = '';
        stream.on('data', data => { text += data; });
        stream.on('close', code => code === 0 ? resolve(text.trim()) : reject(Error('SSH shell check exited with ' + code)));
      });
    });
    if (output !== '42') throw Error('SSH shell check printed unexpected output');
  } finally { shell.end(); }
  const sftpClient = await connect(config.liveFixture.sshUsername, config.liveFixture.sshPassword);
  try {
    await new Promise((resolve, reject) => {
      sftpClient.sftp((err, sftp) => {
        if (err) return reject(Error('SFTP subsystem failed'));
        sftp.readdir('/tmp/mesh-fixture', error => error ? reject(Error('SFTP listing failed')) : resolve());
      });
    });
  } finally { sftpClient.end(); }
  console.log('SSH shell and SFTP work on the local fixture.');
}

// Separate users keep the two authenticator scenarios independent, including their first challenge.
const roles = clipboard ? ['viewer'] : ['viewer', 'notify', 'ordinary', 'trusted'];

// The group owner is not a site administrator. Create test accounts with the stock offline CLI.
async function accounts() {
  const users = {};
  for (const role of roles) {
    const username = 'live-' + role;
    const password = require('node:crypto').randomBytes(24).toString('base64url');
    const result = require('node:child_process').spawnSync(process.execPath, [pkg, '--createaccount', username], {
      cwd: mcDir, timeout: 60000, encoding: 'utf8', env: { ...process.env, MESHCENTRAL_PASS: password },
    });
    if (result.status !== 0 || !/^Done/m.test(result.stdout)) throw Error('Synthetic account creation failed');
    users[role] = { username, password };
  }
  writeJson('accounts.json', users);
}

async function access() {
  const crypto = require('node:crypto');
  const otp = require(require.resolve('otplib', { paths: [pkg] }));
  const certificate = new crypto.X509Certificate(fs.readFileSync(path.join(mcDir, 'meshcentral-data', 'webserver-cert-public.crt')));
  const pin = crypto.createHash('sha256').update(certificate.publicKey.export({ type: 'spki', format: 'der' })).digest('hex');
  const fixture = { pin, authenticators: {}, ...readJson('accounts.json') };
  const owner = session();
  try {
    await owner.ready;
    for (const role of roles) {
      const { username } = fixture[role];
      const grant = await owner.call({ action: 'addmeshuser', meshid: readJson('groups.json').agentMeshId,
        usernames: [username], meshadmin: role === 'notify' ? 256 | 16384 : 256 });
      if (grant.success !== 1 || grant.failed !== 0) throw Error('Limited group grant failed');
      if (role === 'ordinary' || role === 'trusted') {
        const user = session(fixture[role]);
        try {
          await user.ready;
          const { secret } = await user.query('otpauth-request');
          if (!secret) throw Error('Authenticator unavailable');
          const setup = await user.query('otpauth-setup', { secret, token: otp.generateSync({ secret }) });
          if (setup.success !== true) throw Error('Authenticator enrollment failed');
          fixture.authenticators[role] = secret;
        } finally { user.close(); }
      }
    }
    if (clipboard) fixture.owner = readJson('secrets.json');
    writeJson('access.json', fixture);
  } finally { owner.close(); }
}

const commands = { groups, agent, 'x11-agent': () => agent(true), accounts, access, 'ssh-check': sshCheck };
if (clipboard && process.env.MESH_VERSION === '1.3.3' && process.env.RUNNER_ENVIRONMENT === 'github-hosted'
    && /^reference-(desktop|keys|unicode)$/.test(command)) {
  let stage = 'control';
  const failed = () => { console.log(stage); process.exit(1); };
  process.on('uncaughtException', failed);
  setTimeout(failed, 55000);
  const reference = require('./reference.cjs');
  reference(pkg, WebSocket, session, readJson('agent.json').agentNodeId, command.slice(10),
    value => { stage = value; }).then(matched => {
    console.log('tile received · text queued · delivery ' + (matched ? 'matched' : 'timeout'));
    process.exit(0);
  }, failed);
  return;
}
if (!commands[command] || !mcDir || !stateDir) {
  console.error('Usage: node provision.cjs groups|agent|x11-agent|accounts|access|ssh-check <mc-dir> <state-dir>');
  process.exit(2);
}
commands[command]().catch(error => {
  // Messages are fixed strings or server result codes, never credentials.
  console.error(command === 'access' ? 'Limited account or authenticator provisioning failed' : 'Provisioning failed: ' + error.message);
  process.exit(1);
});

#!/usr/bin/env node
/**
 * Cross-platform builder for AutoLua2 Agent APK and (abi x ocr) standalone template APKs
 * plus metadata manifests for AutoLua2 Studio's zero-SDK fast APK repackager.
 */
import { execFileSync, spawnSync } from 'child_process';
import * as crypto from 'crypto';
import * as fs from 'fs';
import * as path from 'path';
import { fileURLToPath } from 'url';
import * as zlib from 'zlib';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const repoRoot = __dirname;

function parseArgs(argv) {
	const opts = {
		abis: ['arm64-v8a', 'x86_64'],
		ocrModes: [false],
		outDir: path.resolve(repoRoot, '..', 'autolua2-studio', 'resources', 'autolua2'),
		agentVariant: 'Debug',
		templateVariant: 'Release',
		agentAbis: 'arm64-v8a,x86_64',
		keystoreFile: '',
		keystorePassword: '',
		keyAlias: '',
		keyPassword: '',
		offline: false,
		skipAgent: false,
	};
	for (let i = 0; i < argv.length; i++) {
		const a = argv[i];
		const next = () => argv[++i];
		if (a === '--abis') opts.abis = next().split(',').map(s => s.trim()).filter(Boolean);
		else if (a === '--ocr') opts.ocrModes = next().split(',').map(s => s.trim().toLowerCase() === 'true');
		else if (a === '--out-dir') opts.outDir = path.resolve(next());
		else if (a === '--agent-variant') opts.agentVariant = next();
		else if (a === '--template-variant') opts.templateVariant = next();
		else if (a === '--agent-abis') opts.agentAbis = next();
		else if (a === '--keystore') opts.keystoreFile = next();
		else if (a === '--ks-pass') opts.keystorePassword = next();
		else if (a === '--key-alias') opts.keyAlias = next();
		else if (a === '--key-pass') opts.keyPassword = next();
		else if (a === '--offline') opts.offline = true;
		else if (a === '--skip-agent') opts.skipAgent = true;
	}
	return opts;
}

function makeSolidPng(width, height, r, g, b) {
	const crcTable = new Uint32Array(256);
	for (let i = 0; i < 256; i++) {
		let c = i;
		for (let k = 0; k < 8; k++) c = (c & 1) ? (0xedb88320 ^ (c >>> 1)) : (c >>> 1);
		crcTable[i] = c >>> 0;
	}
	const crc32 = (buf) => {
		let c = 0xffffffff;
		for (let i = 0; i < buf.length; i++) c = crcTable[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
		return (c ^ 0xffffffff) >>> 0;
	};
	const chunk = (type, data) => {
		const t = Buffer.from(type, 'ascii');
		const len = Buffer.alloc(4); len.writeUInt32BE(data.length, 0);
		const crc = Buffer.alloc(4); crc.writeUInt32BE(crc32(Buffer.concat([t, data])), 0);
		return Buffer.concat([len, t, data, crc]);
	};
	const ihdr = Buffer.alloc(13);
	ihdr.writeUInt32BE(width, 0);
	ihdr.writeUInt32BE(height, 4);
	ihdr[8] = 8; // bit depth
	ihdr[9] = 6; // RGBA
	const rowLen = 1 + width * 4;
	const raw = Buffer.alloc(rowLen * height);
	for (let y = 0; y < height; y++) {
		const off = y * rowLen;
		raw[off] = 0;
		for (let x = 0; x < width; x++) {
			raw[off + 1 + x * 4] = r;
			raw[off + 1 + x * 4 + 1] = g;
			raw[off + 1 + x * 4 + 2] = b;
			raw[off + 1 + x * 4 + 3] = 255;
		}
	}
	const idat = zlib.deflateSync(raw);
	return Buffer.concat([
		Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
		chunk('IHDR', ihdr),
		chunk('IDAT', idat),
		chunk('IEND', Buffer.alloc(0)),
	]);
}

function findAapt2() {
	const exe = process.platform === 'win32' ? 'aapt2.exe' : 'aapt2';
	const roots = [
		process.env.ANDROID_HOME && path.join(process.env.ANDROID_HOME, 'build-tools'),
		process.env.ANDROID_SDK_ROOT && path.join(process.env.ANDROID_SDK_ROOT, 'build-tools'),
		process.env.LOCALAPPDATA && path.join(process.env.LOCALAPPDATA, 'Android', 'Sdk', 'build-tools'),
	].filter(Boolean);
	for (const bt of roots) {
		if (!fs.existsSync(bt)) continue;
		const dirs = fs.readdirSync(bt, { withFileTypes: true }).filter(d => d.isDirectory()).map(d => d.name).sort().reverse();
		for (const d of dirs) {
			const cand = path.join(bt, d, exe);
			if (fs.existsSync(cand)) return cand;
		}
	}
	return null;
}

function runGradle(args) {
	console.log(`>> gradlew ${args.join(' ')}`);
	const isWin = process.platform === 'win32';
	const res = isWin
		? spawnSync('cmd.exe', ['/d', '/c', path.join(repoRoot, 'gradlew.bat'), ...args], { cwd: repoRoot, stdio: 'inherit' })
		: spawnSync(path.join(repoRoot, 'gradlew'), args, { cwd: repoRoot, stdio: 'inherit' });
	if (res.status !== 0) {
		throw new Error(`Gradle failed with exit code ${res.status}`);
	}
}

function findNewestApk(dir) {
	const files = fs.readdirSync(dir).filter(f => f.endsWith('.apk')).map(f => {
		const full = path.join(dir, f);
		return { f, full, unsigned: f.includes('unsigned') ? 1 : 0, mtime: fs.statSync(full).mtimeMs };
	}).sort((a, b) => (a.unsigned - b.unsigned) || (b.mtime - a.mtime));
	if (!files.length) throw new Error(`No APK found in ${dir}`);
	return files[0];
}

const opts = parseArgs(process.argv.slice(2));
const templatesDir = path.join(opts.outDir, 'templates');
fs.mkdirSync(opts.outDir, { recursive: true });
fs.mkdirSync(templatesDir, { recursive: true });
const aapt2 = findAapt2();
console.log(`Output: ${opts.outDir}\naapt2: ${aapt2}`);

const stageProj = path.join(repoRoot, 'app', 'build', 'tmp', 'template_placeholder_project');
fs.rmSync(stageProj, { recursive: true, force: true });
fs.mkdirSync(path.join(stageProj, 'src'), { recursive: true });
fs.mkdirSync(path.join(stageProj, 'res', 'brand'), { recursive: true });
fs.writeFileSync(path.join(stageProj, 'package.json'), JSON.stringify({
	name: 'autolua_template',
	version: '0.0.1',
	description: 'AutoLua2 Standalone Template',
	initEntry: '',
	mainEntry: 'src/main.lua',
	uiEntry: 'ui/main.lua',
	preloadEntry: 'ui/init.lua',
	android: {
		appName: 'AutoLuaTemplate',
		applicationId: 'com.autolua.template.standalone',
		versionCode: 1,
		icon: 'res/brand/ic_launcher.png',
		launchMode: 'showUiThenRun',
		preserveConfigPaths: ['res/config.json', 'res/presets/'],
	},
}, null, 2) + '\n', 'utf8');
fs.writeFileSync(path.join(stageProj, 'src', 'main.lua'), '-- AutoLua2 standalone template placeholder\n', 'utf8');
fs.writeFileSync(path.join(stageProj, 'res', 'brand', 'ic_launcher.png'), makeSolidPng(192, 192, 37, 99, 235));

const signingArgs = opts.keystoreFile ? [
	`-PsigningStoreFile=${opts.keystoreFile}`,
	`-PsigningStorePassword=${opts.keystorePassword}`,
	`-PsigningKeyAlias=${opts.keyAlias}`,
	`-PsigningKeyPassword=${opts.keyPassword}`,
] : [];

if (!opts.skipAgent) {
	const aArgs = [`:app:assembleAgent${opts.agentVariant}`, '--no-daemon', `-PagentAbis=${opts.agentAbis}`];
	if (opts.offline) aArgs.push('--offline');
	if (opts.agentVariant.toLowerCase() === 'release') aArgs.push(...signingArgs);
	runGradle(aArgs);

	const agentDir = path.join(repoRoot, 'app', 'build', 'outputs', 'apk', 'agent', opts.agentVariant.toLowerCase());
	const built = findNewestApk(agentDir);
	const destName = 'autolua2-agent.apk';
	const destPath = path.join(opts.outDir, destName);
	fs.copyFileSync(built.full, destPath);
	let versionName = '0.3.0';
	let versionCode = 2;
	if (aapt2) {
		const badging = execFileSync(aapt2, ['dump', 'badging', destPath], { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
		const vc = badging.match(/versionCode='(\d+)'/);
		const vn = badging.match(/versionName='([^']+)'/);
		if (vc) versionCode = Number(vc[1]);
		if (vn) versionName = vn[1];
	}
	const meta = {
		file: destName,
		sourceFile: built.f,
		packageName: 'com.autolua.autolua2',
		versionName,
		versionCode,
		variant: opts.agentVariant.toLowerCase(),
		abis: opts.agentAbis.split(',').map(s => s.trim()).filter(Boolean),
		bytes: fs.statSync(destPath).size,
		builtAt: new Date().toISOString(),
	};
	fs.writeFileSync(path.join(opts.outDir, 'agent-meta.json'), JSON.stringify(meta, null, 2) + '\n', 'utf8');
	console.log(`Bundled Agent -> ${destPath} (v${versionName} code=${versionCode}, ${meta.bytes} B)`);
}

const manifestPath = path.join(templatesDir, 'manifest.json');
const map = new Map();
if (fs.existsSync(manifestPath)) {
	try {
		const prev = JSON.parse(fs.readFileSync(manifestPath, 'utf8').replace(/^\uFEFF/, ''));
		for (const t of (prev.templates || [])) {
			map.set(`${t.variant}|${t.abi}|ocr=${Boolean(t.includeOcr)}`, t);
		}
	} catch {}
}

for (const abi of opts.abis) {
	for (const ocr of opts.ocrModes) {
		const ocrTag = ocr ? 'ocr' : 'noocr';
		const varLower = opts.templateVariant.toLowerCase();
		const tArgs = [
			`:app:assembleStandalone${opts.templateVariant}`,
			'--no-daemon',
			`-PstandaloneProject=${stageProj}`,
			`-PstandaloneAbis=${abi}`,
			`-PstandaloneIncludeOcr=${ocr}`,
			'-PstandaloneAppId=com.autolua.template.standalone',
			'-PstandaloneAppName=AutoLuaTemplate',
			'-PstandaloneVersionName=0.0.1',
			'-PstandaloneVersionCode=1',
		];
		if (opts.offline) tArgs.push('--offline');
		if (varLower === 'release') tArgs.push(...signingArgs);
		runGradle(tArgs);

		const apkDir = path.join(repoRoot, 'app', 'build', 'outputs', 'apk', 'standalone', varLower);
		const built = findNewestApk(apkDir);
		const outName = `standalone-${varLower}-${abi}-${ocrTag}.apk`;
		const destPath = path.join(templatesDir, outName);
		fs.copyFileSync(built.full, destPath);

		let launcherIconEntry = '';
		if (aapt2) {
			const dump = execFileSync(aapt2, ['dump', 'resources', destPath], { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024, stdio: ['ignore', 'pipe', 'ignore'] });
			let inIcon = false;
			for (const line of dump.split(/\r?\n/)) {
				if (line.includes('mipmap/ic_standalone_launcher')) { inIcon = true; continue; }
				if (inIcon) {
					const m = line.match(/\(file\)\s+(\S+)/);
					if (m) { launcherIconEntry = m[1]; break; }
					if (/^\s*resource\s+0x/.test(line)) break;
				}
			}
		}
		const sha256 = crypto.createHash('sha256').update(fs.readFileSync(destPath)).digest('hex');
		const entry = {
			id: `${varLower}-${abi}-${ocrTag}`,
			file: outName,
			abi,
			abis: [abi],
			includeOcr: Boolean(ocr),
			variant: varLower,
			placeholderPackage: 'com.autolua.template.standalone',
			placeholderAppName: 'AutoLuaTemplate',
			placeholderProjectName: 'autolua_template',
			launcherIconEntry,
			bytes: fs.statSync(destPath).size,
			sha256,
			builtAt: new Date().toISOString(),
		};
		map.set(`${varLower}|${abi}|ocr=${Boolean(ocr)}`, entry);
		console.log(`Built template -> ${destPath} (iconEntry=${launcherIconEntry}, ${entry.bytes} B)`);
	}
}

const manifest = {
	schemaVersion: 1,
	updatedAt: new Date().toISOString(),
	templates: Array.from(map.values()).sort((a, b) => a.id.localeCompare(b.id)),
};
fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 2) + '\n', 'utf8');
console.log(`Wrote manifest -> ${manifestPath} (${manifest.templates.length} entries)`);

#!/usr/bin/env node
/**
 * 交叉校验：服务端 TS 版识别器（dist/tripdetect.js）与安卓端 Kotlin、
 * 离线 Python 三方对同一份真实数据必须给出一致的行程/停留条数。
 *
 * 数据：测试夹具（脱敏轨迹样本）
 * 期望值：离线校验脚本的输出
 */

import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SERVER = path.join(HERE, '..');
const FIX = path.join(SERVER, '..', 'android-app', 'app', 'src', 'test', 'resources', 'tripdetect');

const { detect } = await import(pathToFileURL(path.join(SERVER, 'dist', 'tripdetect.js')).href);

// 各夹具的期望结果
const EXPECTED = {
  'android-2026-11-08': { trips: 0, stays: 3 },
  'android-2026-11-11': { trips: 5, stays: 15 },
  'android-2026-11-12': { trips: 1, stays: 8 },
  'android-2026-11-13': { trips: 3, stays: 4 },
  'android-2026-11-14': { trips: 3, stays: 8 },
  'harmony-2026-11-10': { trips: 4, stays: 10 },
  'harmony-2026-11-14': { trips: 2, stays: 7 },
};

function loadTsv(file) {
  return fs.readFileSync(file, 'utf8').split('\n').filter((l) => l.trim()).map((line) => {
    const c = line.split('\t');
    return {
      ts: Number(c[0]),
      lat: Number(c[1]),
      lon: Number(c[2]),
      accuracy: Number(c[3]),
    };
  });
}

let bad = 0;
for (const [name, exp] of Object.entries(EXPECTED)) {
  const rows = loadTsv(path.join(FIX, `${name}.tsv`));
  const r = detect('2026-11-14', rows);
  const dist = Math.round(r.trips.reduce((s, t) => s + t.distanceM, 0));
  const ok = r.trips.length === exp.trips && r.stays.length === exp.stays;
  if (!ok) bad += 1;
  console.log(
    `${ok ? 'ok  ' : 'FAIL'} ${name.padEnd(20)} 行程 ${r.trips.length}/${exp.trips}`
    + `  停留 ${r.stays.length}/${exp.stays}  行程距离 ${dist} m`,
  );
}
console.log('');
console.log(bad === 0 ? '三方一致。' : `${bad} 个用例对不上。`);
process.exit(bad === 0 ? 0 : 1);

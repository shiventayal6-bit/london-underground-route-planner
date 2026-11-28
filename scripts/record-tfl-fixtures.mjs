import { access, mkdir, readFile, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';

const outputDirectory = resolve(
  process.argv[2] ?? 'tfl/src/test/resources/fixtures/live',
);
const baseUrl = 'https://api.tfl.gov.uk';
const appKey = process.env.TFL_APP_KEY;
const timeoutMs = 12_000;

await mkdir(outputDirectory, { recursive: true });

async function record(path, filename) {
  const destination = resolve(outputDirectory, filename);
  try {
    await access(destination);
    return JSON.parse(await readFile(destination, 'utf8'));
  } catch {
    // Missing or invalid partial fixture: fetch a fresh response.
  }

  const url = new URL(path, baseUrl);
  if (appKey) url.searchParams.set('app_key', appKey);

  let lastError;
  for (let attempt = 1; attempt <= 8; attempt += 1) {
    try {
      const response = await fetch(url, { signal: AbortSignal.timeout(timeoutMs) });
      const body = await response.text();
      if (!response.ok) {
        const failure = new Error(`${path} returned HTTP ${response.status}: ${body.slice(0, 200)}`);
        if (response.status !== 429 && response.status < 500) throw failure;
        lastError = failure;
        const retryAfter = Number(response.headers.get('retry-after'));
        const delayMs = Number.isFinite(retryAfter) && retryAfter > 0
          ? retryAfter * 1_000
          : 1_000 * 2 ** (attempt - 1);
        if (attempt < 8) await new Promise((done) => setTimeout(done, delayMs));
        continue;
      }
      JSON.parse(body);
      await writeFile(destination, `${body}\n`);
      return JSON.parse(body);
    } catch (error) {
      lastError = error;
      if (attempt < 8) await new Promise((done) => setTimeout(done, 250 * 2 ** (attempt - 1)));
    }
  }
  throw lastError;
}

const lines = await record('/Line/Mode/tube', 'lines.json');
const manifest = {
  capturedAt: new Date().toISOString(),
  source: baseUrl,
  endpoints: ['/Line/Mode/tube'],
  lines: [],
};

for (const line of lines) {
  const lineId = line.id.replace(/[^a-zA-Z0-9-]/g, '_');
  const sequencePath = `/Line/${encodeURIComponent(line.id)}/Route/Sequence/outbound`;
  const sequenceFile = `${lineId}.sequence.json`;
  const sequence = await record(sequencePath, sequenceFile);
  manifest.endpoints.push(sequencePath);
  const timetableFiles = [];

  for (const [index, branch] of sequence.stopPointSequences.entries()) {
    const stops = branch.stopPoint ?? [];
    if (stops.length < 2) continue;
    const from = stops[0].id;
    const to = stops.at(-1).id;
    const timetablePath = `/Line/${encodeURIComponent(line.id)}/Timetable/${encodeURIComponent(from)}/to/${encodeURIComponent(to)}`;
    const timetableFile = `${lineId}.timetable-${index + 1}.json`;
    await record(timetablePath, timetableFile);
    manifest.endpoints.push(timetablePath);
    timetableFiles.push(timetableFile);
  }

  manifest.lines.push({ id: line.id, sequenceFile, timetableFiles });
}

const statusPath = '/Line/Mode/tube/Status';
await record(statusPath, 'status.json');
manifest.endpoints.push(statusPath);
await writeFile(resolve(outputDirectory, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`);
console.log(`Recorded ${manifest.endpoints.length} TfL responses in ${outputDirectory}`);

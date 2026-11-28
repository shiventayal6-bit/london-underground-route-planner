import { readdir, readFile, writeFile } from "node:fs/promises";
import { join, extname } from "node:path";
import { brotliCompress, constants, gzip } from "node:zlib";
import { promisify } from "node:util";

const root = new URL("../dist/", import.meta.url);
const brotli = promisify(brotliCompress);
const gzipFile = promisify(gzip);
const compressible = new Set([".css", ".html", ".js", ".json", ".svg", ".txt", ".xml"]);

async function visit(directory) {
  for (const entry of await readdir(directory, { withFileTypes: true })) {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) {
      await visit(path);
      continue;
    }
    if (!compressible.has(extname(entry.name))) continue;
    const content = await readFile(path);
    const [br, gz] = await Promise.all([
      brotli(content, { params: { [constants.BROTLI_PARAM_QUALITY]: 5 } }),
      gzipFile(content, { level: 9 }),
    ]);
    await Promise.all([writeFile(`${path}.br`, br), writeFile(`${path}.gz`, gz)]);
  }
}

await visit(root.pathname);

const fs = require("node:fs");
const path = require("node:path");
const { createHash } = require("node:crypto");
const JSZip = require(path.resolve(__dirname, "../../..", "node_modules/jszip"));

const apkPath = process.argv[2];
const releaseArm64Only = process.argv.includes("--release-arm64-only");

if (!apkPath || !fs.existsSync(apkPath)) {
  console.error("Usage: node verify-apk-elf16k.cjs <path-to.apk> [--release-arm64-only]");
  process.exit(1);
}

function inspectElfLoadAlignments(buf) {
  if (buf.length < 64 || buf[0] !== 0x7f || buf[1] !== 0x45 || buf[2] !== 0x4c || buf[3] !== 0x46) {
    throw new Error("Not a valid ELF binary");
  }
  const eiClass = buf[4];
  const le = buf[5] === 1;
  const aligns = [];
  if (eiClass === 2) {
    const phoff = Number(le ? buf.readBigUInt64LE(32) : buf.readBigUInt64BE(32));
    const phentsize = le ? buf.readUInt16LE(54) : buf.readUInt16BE(54);
    const phnum = le ? buf.readUInt16LE(56) : buf.readUInt16BE(56);
    for (let i = 0; i < phnum; i += 1) {
      const off = phoff + i * phentsize;
      const pType = le ? buf.readUInt32LE(off) : buf.readUInt32BE(off);
      if (pType === 1) {
        const pAlign = Number(le ? buf.readBigUInt64LE(off + 48) : buf.readBigUInt64BE(off + 48));
        aligns.push(pAlign);
      }
    }
  } else {
    const phoff = le ? buf.readUInt32LE(28) : buf.readUInt32BE(28);
    const phentsize = le ? buf.readUInt16LE(42) : buf.readUInt16BE(42);
    const phnum = le ? buf.readUInt16LE(44) : buf.readUInt16BE(44);
    for (let i = 0; i < phnum; i += 1) {
      const off = phoff + i * phentsize;
      const pType = le ? buf.readUInt32LE(off) : buf.readUInt32BE(off);
      if (pType === 1) {
        const pAlign = le ? buf.readUInt32LE(off + 28) : buf.readUInt32BE(off + 28);
        aligns.push(pAlign);
      }
    }
  }
  return aligns;
}

(async () => {
  const zip = await JSZip.loadAsync(fs.readFileSync(apkPath));
  const soEntries = Object.entries(zip.files).filter(([name]) => name.startsWith("lib/") && name.endsWith(".so"));
  if (soEntries.length === 0) {
    console.error("No native .so libraries found in APK (expected libiroh_ffi.so and libjnidispatch.so)");
    process.exit(1);
  }
  let foundIroh = false;
  let foundJna = false;
  const failures = [];
  for (const [entryName, obj] of soEntries) {
    const parts = entryName.split("/");
    const abi = parts[1];
    const libName = parts[2];
    if (releaseArm64Only && abi !== "arm64-v8a") {
      failures.push(`Release APK contains non-arm64 ABI library: ${entryName}`);
    }
    if (libName === "libiroh_ffi.so") foundIroh = true;
    if (libName === "libjnidispatch.so") foundJna = true;
    const buf = await obj.async("nodebuffer");
    const sha = createHash("sha256").update(buf).digest("hex");
    const aligns = inspectElfLoadAlignments(buf);
    const ok = aligns.length > 0 && aligns.every((a) => a >= 0x4000 && (a % 0x4000) === 0);
    console.log(`  ${entryName} sha256=${sha.slice(0, 16)}... PT_LOAD=[${aligns.map((a) => "0x" + a.toString(16)).join(",")}] ${ok ? "OK" : "FAIL"}`);
    if (!ok) {
      failures.push(`${entryName} is not 16 KB (0x4000) aligned`);
    }
  }
  if (!foundIroh) failures.push("Missing libiroh_ffi.so in APK");
  if (!foundJna) failures.push("Missing libjnidispatch.so in APK");
  if (failures.length > 0) {
    for (const f of failures) console.error(`[elf16k] ${f}`);
    process.exit(1);
  }
  console.log(`[elf16k] Verified ${soEntries.length} native libraries (all >= 0x4000 aligned)`);
})().catch((err) => {
  console.error(err);
  process.exit(1);
});

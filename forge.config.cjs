module.exports = {
  packagerConfig: {
    // Keep the existing package/output identity for installed-app upgrades.
    name: "windows-epub-reader",
    asar: { unpack: "**/*.node" },
    icon: "assets/leaf",
    extraResource: ["assets/leaf.ico"],
    // Renderer dependencies are compiled into Vite assets. Main requires
    // zod and @number0/iroh (plus win32-x64 native addon); retain epub.js source as patch/provenance evidence.
    ignore: [/^[/\\](?!(?:dist|node_modules)(?:[/\\]|$)|package\.json$)/, /^[/\\]node_modules[/\\](?!(?:zod|epubjs|@number0(?:[/\\](?:iroh|iroh-win32-x64-msvc))?)(?:[/\\]|$))/],
    arch: "x64",
    platform: "win32",
    executableName: "WindowsEpubReader",
    appCopyright: "Copyright (c) 2025 Leaf contributors",
    win32metadata: {
      CompanyName: "Leaf contributors",
      FileDescription: "Leaf EPUB reader",
      OriginalFilename: "WindowsEpubReader.exe",
      ProductName: "Leaf",
      InternalName: "WindowsEpubReader",
    },
  },
  makers: [
    {
      name: "@electron-forge/maker-squirrel",
      config: {
        name: "WindowsEpubReader",
        title: "Leaf",
        setupExe: "WindowsEpubReaderSetup.exe",
        setupIcon: "assets/leaf.ico",
        noMsi: true,
      },
      platforms: ["win32"],
    },
  ],
  publishers: [],
};

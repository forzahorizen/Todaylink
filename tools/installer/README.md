# Self-extracting installer

`FinalTaskSetup.cs` is the small C# 5 stub used to build the optional
`FinalTask-Setup.exe` self-extractor.  It embeds `FinalTask-Setup.zip` as a
manifest resource named `payload.zip`, extracts it to
`%LOCALAPPDATA%\FinalTask`, and runs `tools\Setup-FinalTask.ps1`.

Build example on Windows with .NET Framework C# compiler:

```powershell
csc.exe /nologo /target:exe /out:FinalTask-Setup.exe `
  /resource:FinalTask-Setup.zip,payload.zip `
  /r:System.IO.Compression.dll /r:System.IO.Compression.FileSystem.dll `
  tools\installer\FinalTaskSetup.cs
```

The normal zip setup (`FinalTask-Setup.cmd`) uses the same tools without the
self-extractor.  Both are AGPL-3.0-only first-party code.

using System;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;

// FinalTask-Setup self-extractor.  The zip payload contains the clean
// FinalTask source tree (server + Android client + admin + push + tools).
// It extracts to %LOCALAPPDATA%\FinalTask and runs the SDK/bootstrap tool.
class FinalTaskSetup
{
    static int Main(string[] args)
    {
        bool extractOnly = args.Length > 0 && args[0] == "--extract-only";
        string dest = Environment.GetEnvironmentVariable("FINAL_TASK_INSTALL_DIR");
        if (String.IsNullOrEmpty(dest))
        {
            dest = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "FinalTask");
        }
        try
        {
            Directory.CreateDirectory(dest);
            Console.WriteLine("FinalTask installer: extracting to " + dest);
            using (Stream stream = typeof(FinalTaskSetup).Assembly.GetManifestResourceStream("payload.zip"))
            {
                if (stream == null)
                {
                    Console.Error.WriteLine("payload.zip resource missing");
                    return 2;
                }
                using (ZipArchive zip = new ZipArchive(stream, ZipArchiveMode.Read))
                {
                    string root = Path.GetFullPath(dest);
                    if (!root.EndsWith(Path.DirectorySeparatorChar.ToString())) root += Path.DirectorySeparatorChar;
                    foreach (ZipArchiveEntry entry in zip.Entries)
                    {
                        string target = Path.GetFullPath(Path.Combine(dest, entry.FullName));
                        if (!target.StartsWith(root, StringComparison.OrdinalIgnoreCase)) continue;
                        if (entry.FullName.EndsWith("/"))
                        {
                            Directory.CreateDirectory(target);
                            continue;
                        }
                        Directory.CreateDirectory(Path.GetDirectoryName(target));
                        entry.ExtractToFile(target, true);
                    }
                }
            }
            if (extractOnly)
            {
                Console.WriteLine("Extraction complete.");
                return 0;
            }

            string script = Path.Combine(dest, @"tools\Setup-FinalTask.ps1");
            if (!File.Exists(script))
            {
                Console.Error.WriteLine("Setup script not found after extraction: " + script);
                return 3;
            }
            string powershell = Environment.ExpandEnvironmentVariables(
                @"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe");
            if (!File.Exists(powershell)) powershell = "powershell.exe";

            string psArgs = "-NoProfile -ExecutionPolicy Bypass -File \"" + script + "\"";
            for (int i = 0; i < args.Length; i++)
            {
                if (args[i] == "--extract-only") continue;
                psArgs += " \"" + args[i].Replace("\"", "\\\"") + "\"";
            }
            ProcessStartInfo info = new ProcessStartInfo(powershell, psArgs);
            info.UseShellExecute = false;
            info.WorkingDirectory = dest;
            Process process = Process.Start(info);
            process.WaitForExit();
            int code = process.ExitCode;
            Console.WriteLine();
            Console.WriteLine("Press Enter to close this window.");
            Console.ReadLine();
            return code;
        }
        catch (Exception ex)
        {
            Console.Error.WriteLine("FinalTask installer failed: " + ex.Message);
            return 1;
        }
    }
}

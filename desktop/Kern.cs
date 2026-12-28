using System.ComponentModel;
using System.Diagnostics;
using System.IO.Compression;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using Microsoft.Win32;

namespace Buendel;

internal enum KernState { Unpacking, Starting, Ready, Failed }

/// <summary>
/// Der Teil, der rechnet und mit den anderen Geräten redet. Er läuft als eigener Prozess neben dem Fenster.
/// Beim ersten Start wird er aus der EXE ausgepackt.
/// </summary>
internal sealed class Kern : IDisposable
{
    /// <summary>Hier liegt alles, was Bündel auf diesem PC anlegt. Die Variable ist zum Testen da.</summary>
    public static readonly string Root = Environment.GetEnvironmentVariable("BUENDEL_ORDNER")
        ?? Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Buendel");

    private static readonly string Home = Path.Combine(Root, "kern");
    public static readonly string Java = Path.Combine(Home, "laufzeit", "bin", "java.exe");

    private readonly Job _job = new();
    private readonly Lock _gate = new();
    private Process? _process;
    private StreamWriter? _log;
    private int _crashes;
    private volatile bool _closing;

    public KernState State { get; private set; } = KernState.Starting;
    public string Problem { get; private set; } = "";
    public Uri? Address { get; private set; }

    /// <summary>Ein Satz, was gerade läuft.</summary>
    public string Status { get; private set; } = "Startet";

    /// <summary>Wahr, solange gerechnet oder geladen wird, auch für andere Geräte.</summary>
    public bool Computing { get; private set; }

    /// <summary>Kommt nicht aus dem Fenster-Thread.</summary>
    public event Action? Changed;

    public void Start() => Task.Run(() =>
    {
        try
        {
            Unpack();
            Set(KernState.Starting);
            Launch();
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException or InvalidDataException or Win32Exception)
        {
            Fail($"Bündel konnte seine Dateien nicht anlegen oder nicht starten. Windows meldet: {e.Message}");
        }
    });

    private void Set(KernState state)
    {
        State = state;
        Changed?.Invoke();
    }

    private void Fail(string problem)
    {
        Problem = problem;
        Computing = false;
        Set(KernState.Failed);
    }

    private void Unpack()
    {
        var wanted = typeof(Kern).Assembly.GetCustomAttributes<AssemblyMetadataAttribute>().First(a => a.Key == "Kern").Value!;
        var mark = Path.Combine(Home, "stand.txt");
        if (File.Exists(mark) && File.ReadAllText(mark) == wanted) return;
        Set(KernState.Unpacking);
        var fresh = Home + ".neu";
        if (Directory.Exists(fresh)) Directory.Delete(fresh, true);
        // Das Paket wird nur hierfür in den Speicher geholt. Bei jedem weiteren Start bleibt es in der EXE.
        using (var zip = Assembly.Load("Buendel.Paket").GetManifestResourceStream("kern.zip")!)
        using (var archive = new ZipArchive(zip))
        {
            archive.ExtractToDirectory(fresh);
        }
        File.WriteAllText(Path.Combine(fresh, "stand.txt"), wanted);
        for (var left = 20; ; left--)
        {
            try
            {
                if (Directory.Exists(Home)) Directory.Delete(Home, true);
                Directory.Move(fresh, Home);
                return;
            }
            catch (Exception e) when (left > 0 && e is (IOException or UnauthorizedAccessException))
            {
                // Virenscanner halten frisch ausgepackte Dateien gern einen Moment fest.
                Thread.Sleep(250);
            }
        }
    }

    private void Launch()
    {
        var data = Path.Combine(Root, "daten");
        Directory.CreateDirectory(data);
        var info = new ProcessStartInfo(Java, "-Xmx256m -XX:+UseSerialGC -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp lib/* de.buendel.pc.MainKt")
        {
            WorkingDirectory = Home,
            CreateNoWindow = true,
            RedirectStandardInput = true,
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            StandardOutputEncoding = Encoding.UTF8,
            StandardErrorEncoding = Encoding.UTF8,
        };
        info.Environment["BUENDEL_DATEN"] = data;
        info.Environment["BUENDEL_CPU"] = Hardware.CpuName();
        info.Environment["BUENDEL_KERNE"] = Hardware.CoreCount().ToString();

        var process = new Process { StartInfo = info, EnableRaisingEvents = true };
        process.OutputDataReceived += (_, line) => Hear(line.Data);
        process.ErrorDataReceived += (_, line) => Log(line.Data);
        process.Exited += (_, _) => Ended(process);
        lock (_gate)
        {
            if (_closing) return;
            _log ??= OpenLog();
            process.Start();
            // Endet dieses Programm, egal wie, nimmt Windows den Kern und llama.cpp mit.
            _job.Add(process);
            _process = process;
        }
        try
        {
            // Andere Programme gehen vor. llama.cpp erbt diese Einstellung.
            process.PriorityClass = ProcessPriorityClass.BelowNormal;
        }
        catch (Exception e) when (e is Win32Exception or InvalidOperationException)
        {
            // Dann eben mit normalem Vorrang.
        }
        process.BeginOutputReadLine();
        process.BeginErrorReadLine();
        TellPower();
    }

    private void Hear(string? line)
    {
        if (line is null) return;
        if (!line.StartsWith('@'))
        {
            Log(line);
            return;
        }
        var gap = line.IndexOf(' ');
        var text = gap < 0 ? "" : line[(gap + 1)..];
        switch (gap < 0 ? line : line[..gap])
        {
            case "@BEREIT":
                Address = new Uri(text);
                Set(KernState.Ready);
                break;
            case "@STATUS":
                Status = text;
                Changed?.Invoke();
                break;
            case "@RECHNET":
                Computing = text == "1";
                Changed?.Invoke();
                break;
            case "@FEHLER":
                Problem = text;
                break;
        }
    }

    private void Ended(Process process)
    {
        if (_closing) return;
        process.WaitForExit(); // Bis alle Zeilen da sind.
        Log($"Kern beendet mit Code {process.ExitCode}");
        Address = null;
        if (Problem != "") Fail(Problem);
        else if (++_crashes > 2) Fail("Bündel ist mehrmals abgestürzt. Näheres steht in " + LogPath);
        else Start();
    }

    /// <summary>Nach einem Fehler noch einmal von vorn.</summary>
    public void Retry()
    {
        if (State != KernState.Failed) return;
        Problem = "";
        _crashes = 0;
        Set(KernState.Starting);
        Start();
    }

    public void TellPower()
    {
        var power = SystemInformation.PowerStatus;
        var none = power.BatteryChargeStatus.HasFlag(BatteryChargeStatus.NoSystemBattery) || power.BatteryLifePercent > 1;
        try
        {
            lock (_gate)
            {
                _process?.StandardInput.WriteLine($"AKKU {(none ? -1 : (int)(power.BatteryLifePercent * 100))} {(power.PowerLineStatus == PowerLineStatus.Online ? 1 : 0)}");
                _process?.StandardInput.Flush();
            }
        }
        catch (Exception e) when (e is IOException or InvalidOperationException)
        {
            // Der Kern endet gerade.
        }
    }

    // ---- Protokoll ----

    private static string LogPath => Path.Combine(Root, "protokoll.txt");

    private static StreamWriter OpenLog()
    {
        if (File.Exists(LogPath) && new FileInfo(LogPath).Length > 1_000_000) File.Delete(LogPath);
        return new StreamWriter(LogPath, append: true) { AutoFlush = true };
    }

    private void Log(string? line)
    {
        if (line is null) return;
        lock (_gate) _log?.WriteLine($"{DateTime.Now:yyyy-MM-dd HH:mm:ss} {line}");
    }

    public void Dispose()
    {
        Process? process;
        lock (_gate)
        {
            _closing = true;
            process = _process;
        }
        if (process is { HasExited: false })
        {
            try
            {
                process.StandardInput.Close();
                process.WaitForExit(8000);
            }
            catch (Exception e) when (e is IOException or InvalidOperationException)
            {
                // Der Kern war schneller.
            }
        }
        _job.Dispose();
        lock (_gate)
        {
            _log?.Dispose();
            _log = null;
        }
    }
}

/// <summary>Bindet Prozesse an dieses Programm. Windows beendet sie, sobald der letzte Griff darauf zu ist.</summary>
internal sealed class Job : IDisposable
{
    private readonly IntPtr _handle = CreateJobObject(IntPtr.Zero, null);

    public Job()
    {
        var limits = new ExtendedLimits { Basic = { LimitFlags = 0x2000 } }; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if (!SetInformationJobObject(_handle, 9, ref limits, Marshal.SizeOf<ExtendedLimits>())) throw new Win32Exception();
    }

    public void Add(Process process)
    {
        if (!AssignProcessToJobObject(_handle, process.Handle)) throw new Win32Exception();
    }

    public void Dispose() => CloseHandle(_handle);

    [StructLayout(LayoutKind.Sequential)]
    private struct BasicLimits
    {
        public long PerProcessTime, PerJobTime;
        public uint LimitFlags;
        public nuint MinimumWorkingSet, MaximumWorkingSet;
        public uint ActiveProcessLimit;
        public nuint Affinity;
        public uint PriorityClass, SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimits
    {
        public BasicLimits Basic;
        public ulong ReadCount, WriteCount, OtherCount, ReadBytes, WriteBytes, OtherBytes;
        public nuint ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr security, string? name);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, int size);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);

    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr handle);
}

internal static class Hardware
{
    public static string CpuName() =>
        Registry.GetValue(@"HKEY_LOCAL_MACHINE\HARDWARE\DESCRIPTION\System\CentralProcessor\0", "ProcessorNameString", null) as string ?? "";

    /// <summary>Echte Kerne. Die doppelt gezählten von Hyper-Threading bringen beim Rechnen nichts.</summary>
    public static int CoreCount()
    {
        var size = 0;
        GetLogicalProcessorInformation(null, ref size);
        var entries = new ProcessorInfo[size / Marshal.SizeOf<ProcessorInfo>()];
        var count = GetLogicalProcessorInformation(entries, ref size) ? entries.Count(e => e.Relationship == 0) : 0;
        return count > 0 ? count : Math.Max(1, Environment.ProcessorCount / 2);
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessorInfo
    {
        public nuint Mask;
        public int Relationship;
        public ulong Detail1, Detail2;
    }

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool GetLogicalProcessorInformation([Out] ProcessorInfo[]? buffer, ref int size);
}

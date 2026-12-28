using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;

namespace Buendel;

/// <summary>
/// Lässt die anderen Geräte zum Kern durch. Ohne Freigabe weist Windows sie ab, besonders wenn es das Heimnetz
/// für ein öffentliches hält. Die Regel gilt nur für Bündel und nur für Geräte im eigenen Netz.
/// </summary>
internal static class Firewall
{
    private const int Inbound = 1, Block = 0, Allowed = 1;

    private static dynamic Create(string id) => Activator.CreateInstance(Type.GetTypeFromProgID(id, throwOnError: true)!)!;

    private static List<dynamic> RulesFor(dynamic policy, string program)
    {
        var found = new List<dynamic>();
        foreach (var rule in policy.Rules)
        {
            if (string.Equals((string?)rule.ApplicationName, program, StringComparison.OrdinalIgnoreCase) && rule.Direction == Inbound) found.Add(rule);
        }
        return found;
    }

    public static bool IsOpen(string program)
    {
        try
        {
            var policy = Create("HNetCfg.FwPolicy2");
            int current = policy.CurrentProfileTypes;
            var guarded = 0;
            foreach (var profile in new[] { 1, 2, 4 })
            {
                if ((current & profile) != 0 && (bool)policy.FirewallEnabled[profile]) guarded |= profile;
            }
            if (guarded == 0) return true;
            var open = 0;
            foreach (var rule in RulesFor(policy, program))
            {
                if (!rule.Enabled) continue;
                int profiles = rule.Profiles;
                if (rule.Action == Block && (profiles & guarded) != 0) return false;
                if (rule.Action == Allowed) open |= profiles;
            }
            return (open & guarded) == guarded;
        }
        catch (Exception e) when (e is COMException or UnauthorizedAccessException)
        {
            // Eine andere Firewall hat übernommen. Dann lässt sich hier nichts sagen.
            return true;
        }
    }

    /// <summary>Fragt über Windows nach Adminrechten und trägt die Regel ein.</summary>
    public static async Task Ask()
    {
        try
        {
            using var process = Process.Start(new ProcessStartInfo(Environment.ProcessPath!, ["--firewall", Kern.Java]) { UseShellExecute = true, Verb = "runas" });
            if (process is not null) await process.WaitForExitAsync();
        }
        catch (Win32Exception)
        {
            // Die Nachfrage wurde abgelehnt.
        }
    }

    /// <summary>Läuft mit Adminrechten. Nimmt deshalb nur den Kern von Bündel an.</summary>
    public static bool Allow(string program)
    {
        if (!program.EndsWith(@"\kern\laufzeit\bin\java.exe", StringComparison.OrdinalIgnoreCase) || !File.Exists(program)) return false;
        try
        {
            AddRules(program);
            return true;
        }
        catch (Exception e) when (e is COMException or UnauthorizedAccessException)
        {
            // Zum Beispiel, wenn eine Firma die Regeln vorgibt.
            return false;
        }
    }

    private static void AddRules(string program)
    {
        var policy = Create("HNetCfg.FwPolicy2");
        // Wer die Nachfrage von Windows weggeklickt hat, hat damit Sperren angelegt. Sie gingen sonst vor.
        foreach (var rule in RulesFor(policy, program)) rule.Enabled = false;
        foreach (var (protocol, ports) in new[] { (6, "8765,8767-8769"), (17, "8766") })
        {
            var rule = Create("HNetCfg.FWRule");
            rule.Name = "Bündel";
            rule.Description = "Lässt andere Geräte im eigenen Netz mit Bündel reden.";
            rule.ApplicationName = program;
            rule.Protocol = protocol;
            rule.LocalPorts = ports;
            rule.RemoteAddresses = "LocalSubnet";
            rule.Direction = Inbound;
            rule.Profiles = 0x7FFFFFFF;
            rule.Action = Allowed;
            rule.Enabled = true;
            policy.Rules.Add(rule);
        }
    }
}

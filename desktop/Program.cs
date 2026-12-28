using System.Security.Cryptography;
using System.Text;

namespace Buendel;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        // So ruft sich das Programm selbst mit Adminrechten auf, nachdem du es erlaubt hast.
        if (args is ["--firewall", var program]) return Firewall.Allow(program) ? 0 : 1;

        // Bündel läuft pro Benutzer nur einmal. Ein zweiter Start holt das offene Fenster nach vorn.
        var name = @"Local\Buendel." + Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(Kern.Root.ToLowerInvariant())))[..16];
        var front = new EventWaitHandle(false, EventResetMode.AutoReset, name, out var first);
        if (!first)
        {
            front.Set();
            return 0;
        }
        // Ist das vorige Fenster gerade erst zu, muss der alte Kern noch fertig werden.
        using var running = new Mutex(false, name + ".kern");
        try
        {
            running.WaitOne(15_000);
        }
        catch (AbandonedMutexException)
        {
            // Das vorige Programm ist abgestürzt. Seinen Kern hat Windows schon beendet.
        }

        ApplicationConfiguration.Initialize();
        using var kern = new Kern();
        Application.Run(new MainWindow(kern, front));
        front.Dispose();
        return 0;
    }
}

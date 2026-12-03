using System.Windows;
using BtFileSync.Core.Updater;

namespace BtFileSync.App;

public partial class App : Application
{
    protected override void OnStartup(StartupEventArgs e)
    {
        GitHubUpdater.CleanupOldExecutableIfPresent();
        base.OnStartup(e);
    }
}

using System;
using System.IO.Pipes;
using System.Windows;

namespace AudioShare
{
    /// <summary>
    /// Interaction logic for App.xaml
    /// </summary>
    public partial class App : Application
    {
        System.Threading.Mutex procMutex;
        private bool _ownsMutex;
        protected override void OnStartup(StartupEventArgs e)
        {
            base.OnStartup(e);
            procMutex = new System.Threading.Mutex(true, "_AUDIO_SHARE_MUTEX", out var result);
            _ownsMutex = result;
            if (!_ownsMutex)
            {
                try
                {
                    using (var clientStream = new NamedPipeClientStream(".", "_AUDIO_SHARE_PIPE", PipeDirection.InOut, PipeOptions.None))
                    {
                        // A stale mutex or a starting/exiting primary instance must
                        // not leave a second invocation hanging forever.
                        clientStream.Connect(1500);
                    }
                }
                catch (Exception)
                {
                }
                Current.Shutdown();
                return;
            }
            MainWindow = new MainWindow();
            MainWindow.Show();
        }

        protected override void OnExit(ExitEventArgs e)
        {
            base.OnExit(e);
            if (_ownsMutex) procMutex?.ReleaseMutex();
            procMutex?.Dispose();
        }
    }
}

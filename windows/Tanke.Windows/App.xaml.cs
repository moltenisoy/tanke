using System.IO;
using System.Windows;

namespace Tanke.Windows
{
public partial class App : System.Windows.Application
{
    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        try
        {
            var window = new MainWindow();
            MainWindow = window;
            window.Show();
        }
        catch (Exception ex)
        {
            string? logPath = null;
            try
            {
                string logDirectory = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Tanke");
                Directory.CreateDirectory(logDirectory);
                logPath = Path.Combine(logDirectory, "startup.log");
                File.AppendAllText(logPath, $"{DateTimeOffset.Now:O}{Environment.NewLine}{ex}{Environment.NewLine}{Environment.NewLine}");
            }
            catch
            {
                // Keep the original startup exception as the one that terminates the app.
            }

            string logMessage = logPath is null
                ? "No se pudo guardar startup.log."
                : $"Detalles guardados en: {logPath}";
            System.Windows.MessageBox.Show(
                $"Tanke no pudo cargar la ventana principal. {logMessage}",
                "Error al iniciar Tanke",
                MessageBoxButton.OK,
                MessageBoxImage.Error);

            throw;
        }
    }
}
}

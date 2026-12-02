using Microsoft.Win32;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;

namespace Tanke.Windows
{
public partial class MainWindow : Window, INotifyPropertyChanged
{
    private readonly ObservableCollection<DeviceInfo> _devices = [];
    private TankeNetworkService? _network;
    private readonly System.Windows.Threading.DispatcherTimer _pruneTimer;
    private bool _sending;
    private string _receiveDirectory;

    public MainWindow()
    {
        InitializeComponent();
        ChooseFilesButton.Click += ChooseFiles_Click;
        ChooseFolderButton.Click += ChooseFolder_Click;
        DropZone.DragEnter += DropZone_DragEnter;
        DropZone.DragOver += DropZone_DragOver;
        DropZone.DragLeave += DropZone_DragLeave;
        DropZone.Drop += DropZone_Drop;
        RefreshButton.Click += Refresh_Click;
        DevicesList.SelectionChanged += DevicesList_SelectionChanged;
        BrowseReceiveButton.Click += BrowseReceive_Click;
        Loaded += (_, _) => Dispatcher.BeginInvoke(DispatcherPriority.ApplicationIdle, new Action(StartNetwork));
        Devices = _devices;
        DataContext = this;
        _receiveDirectory = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "Tanke");
        ReceivePathText.Text = _receiveDirectory;
        try
        {
            Directory.CreateDirectory(_receiveDirectory);
        }
        catch (Exception ex)
        {
            SetStatus($"No se pudo preparar la carpeta de recepción: {ex.Message}. Elige otra carpeta.");
        }

        _pruneTimer = new System.Windows.Threading.DispatcherTimer { Interval = TimeSpan.FromSeconds(5) };
        _pruneTimer.Tick += (_, _) => PruneDevices();
        _pruneTimer.Start();
        Closed += (_, _) => { _pruneTimer.Stop(); _network?.Dispose(); };
    }

    private void StartNetwork()
    {
        if (!IsLoaded || _network is not null) return;

        TankeNetworkService? network = null;
        try
        {
            network = new TankeNetworkService(() => _receiveDirectory);
            network.DeviceDiscovered += OnDeviceDiscovered;
            network.FileReceived += OnFileReceived;
            network.Status += OnNetworkStatus;
            network.Start();
            _network = network;
            network.SearchNow();
        }
        catch (Exception ex)
        {
            network?.Dispose();
            _network?.Dispose();
            _network = null;
            SetStatus($"No se pudo iniciar la recepción local: {ex.Message}");
        }
    }

    public ObservableCollection<DeviceInfo> Devices { get; }
    private DeviceInfo? _selectedDevice;
    public DeviceInfo? SelectedDevice
    {
        get => _selectedDevice;
        set
        {
            if (!Equals(_selectedDevice, value))
            {
                _selectedDevice = value;
                OnPropertyChanged(nameof(SelectedDevice));
            }
        }
    }

    public event PropertyChangedEventHandler? PropertyChanged;
    protected void OnPropertyChanged(string propertyName) =>
        PropertyChanged?.Invoke(this, new PropertyChangedEventArgs(propertyName));

    private void OnDeviceDiscovered(DeviceInfo device)
    {
        Dispatcher.Invoke(() =>
        {
            var existing = _devices.FirstOrDefault(d => d.Id == device.Id && d.Address == device.Address);
            if (existing is null)
                _devices.Add(device);
            else
                existing.SeenNow();
            EmptyDevicesText.Visibility = _devices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        });
    }

    private void OnFileReceived(string displayName)
    {
        Dispatcher.Invoke(() => SetStatus($"Recibido: {displayName} · {DateTime.Now:HH:mm}"));
    }

    private void OnNetworkStatus(string message)
    {
        Dispatcher.Invoke(() => SetStatus(message));
    }

    private void PruneDevices()
    {
        var expired = _devices.Where(d => DateTime.UtcNow - d.LastSeenUtc > TimeSpan.FromSeconds(20)).ToArray();
        foreach (var d in expired) _devices.Remove(d);
        if (SelectedDevice is not null && !_devices.Contains(SelectedDevice))
            SelectedDevice = null;
        EmptyDevicesText.Visibility = _devices.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        if (_devices.Count == 0 && !_sending)
            EmptyDevicesText.Text = "Buscando dispositivos…";
    }

    private void ChooseFiles_Click(object sender, RoutedEventArgs e)
    {
        var dialog = new Microsoft.Win32.OpenFileDialog
        {
            Title = "Elige archivos para enviar",
            Multiselect = true,
            CheckFileExists = true,
            CheckPathExists = true
        };
        if (dialog.ShowDialog(this) == true)
            _ = SendPathsAsync(dialog.FileNames);
    }

    private void ChooseFolder_Click(object sender, RoutedEventArgs e)
    {
        using var dialog = new System.Windows.Forms.FolderBrowserDialog
        {
            Description = "Elige una carpeta para enviar",
            UseDescriptionForTitle = true,
            ShowNewFolderButton = false
        };
        if (dialog.ShowDialog() == System.Windows.Forms.DialogResult.OK && !string.IsNullOrWhiteSpace(dialog.SelectedPath))
            _ = SendPathsAsync([dialog.SelectedPath]);
    }

    private void BrowseReceive_Click(object sender, RoutedEventArgs e)
    {
        using var dialog = new System.Windows.Forms.FolderBrowserDialog
        {
            Description = "Elige dónde guardar los archivos recibidos",
            UseDescriptionForTitle = true,
            ShowNewFolderButton = true,
            SelectedPath = _receiveDirectory
        };
        if (dialog.ShowDialog() == System.Windows.Forms.DialogResult.OK && !string.IsNullOrWhiteSpace(dialog.SelectedPath))
        {
            try
            {
                string selectedDirectory = Path.GetFullPath(dialog.SelectedPath);
                Directory.CreateDirectory(selectedDirectory);
                _receiveDirectory = selectedDirectory;
                ReceivePathText.Text = _receiveDirectory;
                SetStatus("Carpeta de recepción actualizada.");
            }
            catch (Exception ex)
            {
                SetStatus($"No se pudo usar esa carpeta: {ex.Message}");
            }
        }
    }

    private void Refresh_Click(object sender, RoutedEventArgs e)
    {
        var network = _network;
        if (network is null)
        {
            SetStatus("La red local no está disponible. Cierra y vuelve a abrir Tanke para reintentar.");
            return;
        }
        network.SearchNow();
        SetStatus("Buscando dispositivos en la red…");
    }

    private void DevicesList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (DevicesList.SelectedItem is DeviceInfo device)
            SelectedDevice = device;
    }

    private void DropZone_DragEnter(object sender, System.Windows.DragEventArgs e) => SetDropEffect(e);
    private void DropZone_DragOver(object sender, System.Windows.DragEventArgs e) => SetDropEffect(e);

    private void DropZone_DragLeave(object sender, System.Windows.DragEventArgs e)
    {
        DropZone.Background = new SolidColorBrush(System.Windows.Media.Color.FromRgb(247, 249, 252));
    }

    private void DropZone_Drop(object sender, System.Windows.DragEventArgs e)
    {
        DropZone.Background = new SolidColorBrush(System.Windows.Media.Color.FromRgb(247, 249, 252));
        e.Handled = true;
        if (e.Data.GetData(System.Windows.DataFormats.FileDrop) is string[] paths)
            _ = SendPathsAsync(paths);
    }

    private void SetDropEffect(System.Windows.DragEventArgs e)
    {
        bool valid = e.Data.GetDataPresent(System.Windows.DataFormats.FileDrop);
        e.Effects = valid ? System.Windows.DragDropEffects.Copy : System.Windows.DragDropEffects.None;
        e.Handled = true;
        DropZone.Background = new SolidColorBrush(valid
            ? System.Windows.Media.Color.FromRgb(234, 241, 255)
            : System.Windows.Media.Color.FromRgb(247, 249, 252));
    }

    private async Task SendPathsAsync(IEnumerable<string> paths)
    {
        if (_sending) return;
        var network = _network;
        if (network is null)
        {
            SetStatus("La red local no está disponible. Espera a que inicie o vuelve a abrir Tanke.");
            return;
        }

        if (SelectedDevice is not DeviceInfo device)
        {
            SetStatus("Selecciona primero un dispositivo de la lista.");
            return;
        }

        var items = paths.Where(p => File.Exists(p) || Directory.Exists(p)).Distinct(StringComparer.OrdinalIgnoreCase).ToArray();
        if (items.Length == 0)
        {
            SetStatus("No se encontró ningún archivo o carpeta válido.");
            return;
        }

        _sending = true;
        SetBusy(true);
        try
        {
            for (int i = 0; i < items.Length; i++)
            {
                var item = items[i];
                string name = Directory.Exists(item) ? new DirectoryInfo(item).Name : Path.GetFileName(item);
                TransferStatusText.Text = $"Enviando {i + 1} de {items.Length}: {name} a {device.Name}…";
                await network.SendPathAsync(device, item);
            }
            SetStatus(items.Length == 1 ? "Envío completado." : $"Envío completado: {items.Length} elementos.");
        }
        catch (Exception ex)
        {
            SetStatus($"No se pudo completar el envío: {ex.Message}");
        }
        finally
        {
            _sending = false;
            SetBusy(false);
        }
    }

    private void SetBusy(bool busy)
    {
        ChooseFilesButton.IsEnabled = !busy;
        ChooseFolderButton.IsEnabled = !busy;
        BrowseReceiveButton.IsEnabled = !busy;
        RefreshButton.IsEnabled = !busy;
        TransferProgress.Visibility = busy ? Visibility.Visible : Visibility.Collapsed;
        TransferProgress.IsIndeterminate = busy;
        if (!busy) TransferProgress.Value = 0;
    }

    private void SetStatus(string text)
    {
        TransferStatusText.Text = text;
    }
}

public sealed class DeviceInfo
{
    public DeviceInfo(string id, string name, string address, int port, string platform)
    {
        Id = id;
        Name = string.IsNullOrWhiteSpace(name) ? address : name;
        Address = address;
        Port = port;
        Platform = platform;
        LastSeenUtc = DateTime.UtcNow;
    }

    public string Id { get; }
    public string Name { get; }
    public string Address { get; }
    public int Port { get; }
    public string Platform { get; }
    public string Icon => Platform.Equals("android", StringComparison.OrdinalIgnoreCase) ? "▯" : "▣";
    public DateTime LastSeenUtc { get; private set; }
    public void SeenNow() => LastSeenUtc = DateTime.UtcNow;
}
}

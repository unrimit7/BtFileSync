using System.Windows;

namespace BtFileSync.App;

public partial class PromptDialog : Window
{
    public string ResponseText => InputBox.Text;

    public PromptDialog(string title, string label, string defaultValue = "")
    {
        InitializeComponent();
        Title = title;
        PromptLabel.Text = label;
        InputBox.Text = defaultValue;
        InputBox.SelectAll();
        Loaded += (_, _) => InputBox.Focus();
    }

    private void Ok_Click(object sender, RoutedEventArgs e)
    {
        DialogResult = true;
        Close();
    }

    private void Cancel_Click(object sender, RoutedEventArgs e)
    {
        DialogResult = false;
        Close();
    }
}

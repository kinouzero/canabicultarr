using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Media;
using Windows.UI;

namespace Canabicultarr.Prototype;

// Keep the WinUI control templates and let Windows supply all high-contrast resources.
internal sealed class DesktopPalette
{
    private readonly ResourceDictionary light = new();
    private readonly ResourceDictionary dark = new();

    public DesktopPalette(ResourceDictionary resources, PaletteSettings palette)
    {
        Apply(palette);
        var colors = new ResourceDictionary();
        colors.ThemeDictionaries["Default"] = dark;
        colors.ThemeDictionaries["Light"] = light;
        colors.ThemeDictionaries["HighContrast"] = new ResourceDictionary();
        resources.MergedDictionaries.Add(colors);
    }

    public void Apply(PaletteSettings palette)
    {
        // Canvas, surface, subtle, border, text, accent and focus from the web presets.
        switch (palette.Value)
        {
            case "custom":
                SetCustom(light, palette.Colors.Light);
                SetCustom(dark, palette.Colors.Dark);
                break;
            case "ocean":
                Set(light, 0xf2f7fb, 0xffffff, 0xeaf2f9, 0xd0e0ed, 0x203b51, 0x256c94, 0x3684b1);
                Set(dark, 0x0e1922, 0x172733, 0x203442, 0x365165, 0xe0edf5, 0x28779e, 0x7fbfe2);
                break;
            case "terracotta":
                Set(light, 0xfaf5f1, 0xfffdfb, 0xf5ebe3, 0xe7d5c9, 0x51392f, 0xa65539, 0xb86b4d);
                Set(dark, 0x211713, 0x2d211b, 0x3a2b23, 0x594237, 0xf3e6dc, 0xa95f40, 0xe8ac86);
                break;
            case "slate":
                Set(light, 0xf4f5f7, 0xffffff, 0xeceff3, 0xd8dde5, 0x293443, 0x586681, 0x7284a2);
                Set(dark, 0x141820, 0x1e2530, 0x293341, 0x3e4b5e, 0xe6ebf3, 0x596e91, 0xa3b8db);
                break;
            default:
                Set(light, 0xf6f8f3, 0xffffff, 0xf0f4e9, 0xdce5d5, 0x2a4030, 0x607b45, 0x648752);
                Set(dark, 0x111812, 0x1b241d, 0x222e24, 0x364438, 0xe2eade, 0x577740, 0x9bbf7f);
                break;
        }
    }

    private void SetCustom(ResourceDictionary theme, PaletteMode mode)
    {
        int accent = mode.DisplayAccent;
        Set(theme, mode.Canvas, mode.Surface, mode.Subtle, mode.Border, mode.Text,
            accent, accent, mode.OnAccent, accent);
    }

    internal static Color Rgb(int rgb) => Color.FromArgb(255, (byte)(rgb >> 16), (byte)(rgb >> 8), (byte)rgb);

    private void Set(ResourceDictionary theme, int canvas, int surface, int subtle, int border, int text,
        int accent, int focus, int onAccent = 0xffffff, int? link = null)
    {
        // Update brush instances in place so open dialogs and unsaved controls stay mounted.
        void Paint(int rgb, params string[] keys)
        {
            var color = Rgb(rgb);
            foreach (var key in keys)
            {
                if (theme.TryGetValue(key, out var value) && value is SolidColorBrush brush) brush.Color = color;
                else theme[key] = new SolidColorBrush(color);
            }
        }

        Paint(canvas, "ApplicationPageBackgroundThemeBrush", "ContentDialogBackground");
        Paint(surface, "ContentDialogTopOverlay", "CardBackgroundFillColorDefaultBrush", "ButtonBackground",
            "ComboBoxBackground", "ComboBoxBackgroundUnfocused", "TextControlBackground", "TextControlBackgroundFocused");
        Paint(subtle, "ButtonBackgroundPointerOver", "ComboBoxBackgroundPointerOver", "TextControlBackgroundPointerOver");
        Paint(border, "ContentDialogBorderBrush", "ContentDialogSeparatorBorderBrush", "ButtonBorderBrush");
        Paint(text, "DefaultTextForegroundThemeBrush", "ContentDialogForeground", "ButtonForeground",
            "ComboBoxForeground", "TextControlForeground", "TextControlForegroundFocused");
        Paint(focus, "ButtonBorderBrushPointerOver", "TextControlBorderBrushFocused");
        Paint(link ?? (theme == dark ? 0x79baff : 0x1767a6), "HyperlinkButtonForeground");
        Paint(accent, "AccentButtonBackground");
        Paint(onAccent, "AccentButtonForeground");
    }
}

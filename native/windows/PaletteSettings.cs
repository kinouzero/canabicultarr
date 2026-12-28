using System;
using System.Globalization;
using System.IO;
using System.Linq;

namespace Canabicultarr.Prototype;

internal sealed record PaletteMode(int Accent, int Canvas, int Surface)
{
    internal static double Luminance(int rgb)
    {
        static double Linear(int value)
        {
            double channel = (value & 255) / 255.0;
            return channel <= 0.04045 ? channel / 12.92 : Math.Pow((channel + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * Linear(rgb >> 16) + 0.7152 * Linear(rgb >> 8) + 0.0722 * Linear(rgb);
    }

    public bool Dark => Luminance(Canvas) <= 0.08;
    public int Text => Dark ? 0xf3f3f3 : 0x202020;
    public int OnAccent => Dark ? 0 : 0xffffff;
    public int Subtle => Blend(Surface, Text, 6);
    public int Border => Blend(Surface, Text, 23);

    private static int Blend(int from, int to, int percent)
    {
        int Channel(int shift) =>
            (((from >> shift) & 255) * (100 - percent) + ((to >> shift) & 255) * percent) / 100;
        return (Channel(16) << 16) | (Channel(8) << 8) | Channel(0);
    }

    // Keep the saved swatch intact. The same accent serves as link text and button fill.
    public int DisplayAccent
    {
        get
        {
            double background = Dark ? Math.Max(Luminance(Canvas), Luminance(Surface))
                : Math.Min(Luminance(Canvas), Luminance(Surface));
            int target = Dark ? 0xffffff : 0;
            for (int step = 0; step < 100; step += 2)
            {
                var color = Blend(Accent, target, step);
                var ratio = (Luminance(color) + 0.05) / (background + 0.05);
                if ((Dark ? ratio : 1 / ratio) >= 4.5) return color;
            }
            return target;
        }
    }
}

internal sealed record PaletteColors(PaletteMode Light, PaletteMode Dark)
{
    public static readonly PaletteColors Botanical = new(
        new(0x607b45, 0xf6f8f3, 0xffffff), new(0x9bbf7f, 0x111812, 0x1b241d));

    public string[] Values => [Format(Light.Accent), Format(Light.Canvas), Format(Light.Surface),
        Format(Dark.Accent), Format(Dark.Canvas), Format(Dark.Surface)];
    private static string Format(int rgb) => $"#{rgb:X6}";

    public static string? Validate(string[] fields, out PaletteColors colors)
    {
        colors = Botanical;
        if (fields.Length != 6) return "paletteInvalid";
        var rgb = new int[6];
        for (int i = 0; i < fields.Length; i++)
        {
            var value = fields[i].Trim();
            if (value.StartsWith('#')) value = value[1..];
            if (value.Length != 6 || !value.All(Uri.IsHexDigit)) return "paletteInvalid";
            rgb[i] = int.Parse(value, NumberStyles.HexNumber, CultureInfo.InvariantCulture);
        }
        if (PaletteMode.Luminance(rgb[1]) < 0.65 || PaletteMode.Luminance(rgb[2]) < 0.65 ||
            PaletteMode.Luminance(rgb[4]) > 0.08 || PaletteMode.Luminance(rgb[5]) > 0.08)
            return "paletteContrast";
        colors = new(new(rgb[0], rgb[1], rgb[2]), new(rgb[3], rgb[4], rgb[5]));
        return null;
    }
}

internal sealed class PaletteSettings : DisplayPreferences.IChoice
{
    private static readonly string[] Presets = ["botanical", "ocean", "terracotta", "slate", "custom"];
    private readonly string path;
    public int Index { get; private set; }
    public string Value => Presets[Index];
    public PaletteColors Colors { get; private set; } = PaletteColors.Botanical;
    public bool ReadError { get; }

    public PaletteSettings(string directory)
    {
        path = Path.Combine(directory, "palette");
        try
        {
            if (new FileInfo(path) is not { Exists: true } file) return;
            if (file.Length > 128) { ReadError = true; return; }
            var lines = File.ReadAllLines(path);
            if (lines.Length == 0) return;
            if (lines.Length > 1)
            {
                if (PaletteColors.Validate(lines[1..], out var colors) != null) { ReadError = true; return; }
                Colors = colors;
            }
            Index = Math.Max(0, Array.IndexOf(Presets, lines[0].Trim()));
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            ReadError = true;
        }
    }

    public bool Save(int index) => Save(index, Colors);
    public bool SaveCustom(PaletteColors colors) => Save(Array.IndexOf(Presets, "custom"), colors);

    private bool Save(int index, PaletteColors colors)
    {
        if (index < 0 || index >= Presets.Length) return false;
        try
        {
            // Replace the selection and both variants together, even when returning to a preset.
            Directory.CreateDirectory(Path.GetDirectoryName(path)!);
            string[] lines = [Presets[index], ..colors.Values];
            File.WriteAllLines(path + ".tmp", lines);
            File.Move(path + ".tmp", path, true);
            Index = index;
            Colors = colors;
            return true;
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            return false;
        }
    }
}

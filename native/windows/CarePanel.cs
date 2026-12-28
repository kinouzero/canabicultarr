using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading.Tasks;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Canabicultarr.Prototype;

internal sealed partial class ConnectionDialog
{
    private Task EditCare(ConnectionState state, PhotoTarget plant, string kind)
    {
        ResetView();
        Text(plant.Label);
        Heading(kind);
        var type = new TextBox { Header = labels["careType"], MaxLength = 80 };
        var volume = new TextBox { Header = labels["waterLiters"], Text = plant.WaterLiters ?? "", MaxLength = 13 };
        var entries = new List<(CareProduct Ingredient, ComboBox Source, TextBox Dose)>();
        if (kind == "maintenance") form.Children.Add(type);
        else
        {
            form.Children.Add(volume);
            Text(labels[plant.Products.Length == 0 ? "carePlain" : "careRecipe"]);
            foreach (var product in plant.Products)
            {
                var choice = new ComboBox
                {
                    Header = product.Name, HorizontalAlignment = HorizontalAlignment.Stretch,
                    ItemsSource = product.Balances.Select(place => place.Name).Prepend(labels["careSkip"]).ToArray(),
                    SelectedIndex = 0
                };
                var dose = new TextBox
                {
                    Header = labels["careDose"] + " (" + product.Unit + "/L)", MaxLength = 13,
                    Text = product.Dose, Visibility = Visibility.Collapsed
                };
                choice.SelectionChanged += (_, _) =>
                    dose.Visibility = choice.SelectedIndex > 0 ? Visibility.Visible : Visibility.Collapsed;
                form.Children.Add(choice);
                form.Children.Add(dose);
                entries.Add((product, choice, dose));
            }
        }
        var comment = new TextBox { Header = labels["careComment"], AcceptsReturn = true, MaxLength = 2000 };
        form.Children.Add(comment);
        Task Record(bool attach)
        {
            var products = entries.Where(entry => entry.Source.SelectedIndex > 0).Select(entry => new
            {
                itemId = entry.Ingredient.Id,
                balanceId = entry.Ingredient.Balances[entry.Source.SelectedIndex - 1].Id,
                dose = entry.Dose.Text
            }).ToArray();
            if ((kind == "maintenance" && string.IsNullOrWhiteSpace(type.Text)) ||
                (products.Length > 0 && string.IsNullOrWhiteSpace(volume.Text)))
            {
                message.Text = labels["careInvalid"];
                return Task.CompletedTask;
            }
            var action = new
            {
                kind, id = plant.Id, version = plant.Version, comment = comment.Text, products,
                maintenanceType = kind == "maintenance" ? type.Text : null,
                liters = kind == "watering" ? volume.Text : null
            };
            return attach ? ChooseFile(action, true) : Transfer(action);
        }
        Action("careSave", () => Record(false));
        if (plant.CanAttach)
        {
            Action("careWithFile", () => Record(true));
            Text(labels["careFileHint"]);
        }
        Action("cancel", () => { Directory(state); return Task.CompletedTask; });
        return Task.CompletedTask;
    }

    private void CareSummary(CareDraft draft)
    {
        Text(draft.Label ?? labels["careUnknown"]);
        Text(Timestamp(draft.CreatedAt));
        if (draft.Kind != null) Text(labels[draft.Kind]);
        if (!string.IsNullOrEmpty(draft.Detail)) Text(draft.Detail);
        if (draft.Attached) Text(labels["careAttached"]);
    }

    private void ShowCareDrafts(ConnectionState state, CareDraft[] drafts)
    {
        if (drafts.Length > 0) Heading("pendingCare");
        foreach (var draft in drafts)
        {
            CareSummary(draft);
            if (draft.Error != null) Text(labels[draft.Error]);
            if (draft.RetryAt is long time) Text(labels["retryAt"] + " " + Timestamp(time));
            if (!draft.Paused) continue;

            Task ConfirmCare(string kind)
            {
                ResetView();
                Text(labels[kind + "Warning"]);
                CareSummary(draft);
                Action("cancel", () => { Directory(state); return Task.CompletedTask; });
                Action(kind, () => Transfer(new { kind, id = draft.Id, attempts = draft.Attempts, version = draft.Version }));
                return Task.CompletedTask;
            }
            if (draft.Version != null) Action("retryCare", () => ConfirmCare("retryCare"));
            Action("discardCare", () => ConfirmCare("discardCare"));
        }
    }
}

"""Device-local display formats. Keep serialized dates and quantities independent of the UI."""

from locale import localeconv

from gi.repository import GLib

LANGUAGES = ("system", "en", "fr")
_preference = "system"


def load_choice(path, choices):
    try:
        value = path.read_text(encoding="utf-8").strip()
    except (OSError, UnicodeError):
        return choices[0]
    return value if value in choices else choices[0]


def startup_language(directory):
    # All windows share the language selected at launch. Never change LC_* for worker threads.
    global _preference
    _preference = load_choice(directory / "language", LANGUAGES)
    return language()


def language(choice=None):
    selected = choice or _preference
    if selected == "system":
        return "fr" if GLib.get_language_names()[0].startswith("fr") else "en"
    return selected


def display_number(value):
    point = localeconv()["decimal_point"] if _preference == "system" else ("," if _preference == "fr" else ".")
    return value.replace(".", point)


def display_date(value, pattern="%x"):
    if _preference != "system":
        pattern = pattern.replace("%x", "%d/%m/%Y" if _preference == "fr" else "%m/%d/%Y")
        pattern = pattern.replace("%X", "%H:%M:%S")
    return value.format(pattern) if isinstance(value, GLib.DateTime) else value.strftime(pattern)


def weekday(day, labels):
    return labels["calendarWeekdayNames"].split()[day.weekday()]

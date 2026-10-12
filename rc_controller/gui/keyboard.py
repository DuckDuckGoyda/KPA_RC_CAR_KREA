"""Layout-independent key bindings.

With a Russian layout active, Qt reports the physical W key as "Ц". Bindings
therefore match the Qt key, the same physical key on ЙЦУКЕН, and on Windows
also the virtual-key code (which ignores the layout entirely).

Driving keys ignore modifiers, so W keeps driving with Shift held. Button-pad
keys match them exactly, so "1", "Num+1" and "Ctrl+1" are three different keys.
"""

from __future__ import annotations

import sys

from PyQt6.QtCore import QKeyCombination, Qt
from PyQt6.QtGui import QKeyEvent, QKeySequence
from PyQt6.QtWidgets import QAbstractSpinBox, QLineEdit, QPlainTextEdit, QTextEdit, QWidget

_QWERTY = "QWERTYUIOPASDFGHJKLZXCVBNM"
_JCUKEN = "ЙЦУКЕНГШЩЗФЫВАПРОЛДЯЧСМИТЬ"
_RU_SAME_KEY = {ord(lat): ord(cyr) for lat, cyr in zip(_QWERTY, _JCUKEN, strict=True)}
_LATIN_SAME_KEY = {cyr: lat for lat, cyr in _RU_SAME_KEY.items()}

_VK_SPECIAL = {
    Qt.Key.Key_Space.value: 0x20,
    Qt.Key.Key_Up.value: 0x26,
    Qt.Key.Key_Down.value: 0x28,
    Qt.Key.Key_Left.value: 0x25,
    Qt.Key.Key_Right.value: 0x27,
}

_KEY_MASK = ~Qt.KeyboardModifier.KeyboardModifierMask.value & 0xFFFFFFFF
_KEYPAD = Qt.KeyboardModifier.KeypadModifier.value
_MODIFIERS = (
    Qt.KeyboardModifier.ShiftModifier.value
    | Qt.KeyboardModifier.ControlModifier.value
    | Qt.KeyboardModifier.AltModifier.value
    | Qt.KeyboardModifier.MetaModifier.value
    | _KEYPAD
)
_MODIFIER_KEYS = {
    Qt.Key.Key_Shift.value,
    Qt.Key.Key_Control.value,
    Qt.Key.Key_Alt.value,
    Qt.Key.Key_AltGr.value,
    Qt.Key.Key_Meta.value,
    Qt.Key.Key_CapsLock.value,
    Qt.Key.Key_NumLock.value,
    Qt.Key.Key_ScrollLock.value,
    Qt.Key.Key_unknown.value,
}

# Taken by the window itself (menus, macro tab); a button bound to one of them would never fire.
RESERVED_SHORTCUTS = ("F1", "F5", "Ctrl+R", "Ctrl+S", "Ctrl+Q")
DRIVE_ACTION_NAMES = {"forward": "вперёд", "backward": "назад", "left": "влево", "right": "вправо", "stop": "стоп"}


class KeyBindingError(ValueError):
    def __init__(self, where: str, reason: str) -> None:
        super().__init__(f"{where}: {reason}")
        self.where = where
        self.reason = reason


def parse_key(name: str) -> tuple[int, int]:
    """Key name ("W", "Num+1", "Ctrl+H", "F2") -> (key, modifiers). Raises ValueError."""
    sequence = QKeySequence.fromString(name.strip(), QKeySequence.SequenceFormat.PortableText)
    if sequence.count() != 1:
        raise ValueError(name)
    combined = sequence[0].toCombined()
    key = combined & _KEY_MASK
    if key == Qt.Key.Key_unknown.value or key in _MODIFIER_KEYS:
        raise ValueError(name)
    # A Cyrillic letter means the physical key under it ("Ц" is W).
    return _LATIN_SAME_KEY.get(key, key), combined & _MODIFIERS


def key_text(key: int, modifiers: int) -> str:
    return QKeySequence(QKeyCombination.fromCombined(modifiers | key)).toString(
        QKeySequence.SequenceFormat.PortableText
    )


def key_from_event(event: QKeyEvent) -> str | None:
    """Name of the key just pressed, for recording a binding; None for a lone modifier."""
    key = event.key()
    if key in _MODIFIER_KEYS or not key:
        return None
    modifiers = event.modifiers().value & _MODIFIERS
    if sys.platform == "win32" and not modifiers & _KEYPAD:
        # Letters and digits by physical key, whatever the layout (and Shift+1 stays "Shift+1", not "!").
        vk = event.nativeVirtualKey()
        if 0x30 <= vk <= 0x39 or 0x41 <= vk <= 0x5A:
            key = vk
    return key_text(_LATIN_SAME_KEY.get(key, key), modifiers)


class KeyMap:
    def __init__(self, bindings: dict[str, str], *, exact: bool = False, where: str = "keys.{}") -> None:
        """``bindings`` maps action -> key name; ``where`` formats an action into an error location."""
        self._exact = exact
        self._by_key: dict[tuple[int, int], str] = {}
        self._by_vk: dict[tuple[int, int], str] = {}
        for action, name in bindings.items():
            try:
                key, modifiers = parse_key(name)
            except ValueError:
                raise KeyBindingError(where.format(action), f"не удалось распознать клавишу «{name}»") from None
            if not exact:
                modifiers = 0
            other = self._by_key.get((key, modifiers))
            if other is not None:
                raise KeyBindingError(where.format(action), f"клавиша «{name}» уже занята ({where.format(other)})")
            self._by_key[(key, modifiers)] = action
            if key in _RU_SAME_KEY:
                self._by_key[(_RU_SAME_KEY[key], modifiers)] = action
            if not modifiers & _KEYPAD:
                if 0x30 <= key <= 0x39 or 0x41 <= key <= 0x5A:
                    self._by_vk[(key, modifiers)] = action
                elif key in _VK_SPECIAL:
                    self._by_vk[(_VK_SPECIAL[key], modifiers)] = action

    def action_for(self, event: QKeyEvent) -> str | None:
        modifiers = event.modifiers().value & _MODIFIERS if self._exact else 0
        action = self._by_key.get((event.key(), modifiers))
        if action is None and sys.platform == "win32":
            action = self._by_vk.get((event.nativeVirtualKey(), modifiers))
        return action


def button_key_problem(name: str, drive_keys: dict[str, str]) -> str | None:
    """Why ``name`` can't be a button key, or None if it can."""
    try:
        key, modifiers = parse_key(name)
    except ValueError:
        return f"не удалось распознать клавишу «{name}»"
    if key == Qt.Key.Key_Escape.value:
        return "Esc — всегда аварийная остановка"
    for action, drive_name in drive_keys.items():
        try:
            drive_key = parse_key(drive_name)[0]
        except ValueError:
            continue
        if drive_key == key:
            return f"клавиша {key_text(key, 0)} занята управлением ({DRIVE_ACTION_NAMES.get(action, action)})"
    for shortcut in RESERVED_SHORTCUTS:
        if parse_key(shortcut) == (key, modifiers):
            return f"{shortcut} — сочетание самой программы"
    return None


def same_key(a: str, b: str) -> bool:
    try:
        return parse_key(a) == parse_key(b)
    except ValueError:
        return False


def button_keymap(keys: list[str], drive_keys: dict[str, str]) -> KeyMap:
    """Key map for the button pad (actions are 1-based button numbers). Raises KeyBindingError."""
    where = "button[{}].key"
    for number, name in enumerate(keys, start=1):
        if name:
            problem = button_key_problem(name, drive_keys)
            if problem:
                raise KeyBindingError(where.format(number), problem)
    bindings = {str(number): name for number, name in enumerate(keys, start=1) if name}
    return KeyMap(bindings, exact=True, where=where)


def is_text_input(widget: QWidget | None) -> bool:
    """True if keystrokes should go to the widget as typing rather than driving."""
    if isinstance(widget, QLineEdit):
        return not widget.isReadOnly()
    if isinstance(widget, (QPlainTextEdit, QTextEdit)):
        return not widget.isReadOnly()
    return isinstance(widget, QAbstractSpinBox)

import pytest
from PyQt6.QtCore import QEvent, Qt
from PyQt6.QtGui import QKeyEvent

from rc_controller.gui.keyboard import KeyBindingError, KeyMap, button_key_problem, button_keymap, key_from_event

DRIVE = {"forward": "W", "backward": "S", "left": "A", "right": "D", "stop": "Space"}
NUM = Qt.KeyboardModifier.KeypadModifier
NONE = Qt.KeyboardModifier.NoModifier


def press(key, modifiers=NONE, text=""):
    return QKeyEvent(QEvent.Type.KeyPress, key, modifiers, text)


def test_driving_keys_ignore_modifiers(qapp):
    keymap = KeyMap(DRIVE)
    assert keymap.action_for(press(Qt.Key.Key_W, Qt.KeyboardModifier.ShiftModifier)) == "forward"
    assert keymap.action_for(press(ord("Ц"))) == "forward"


def test_button_keys_match_exactly(qapp):
    keymap = button_keymap(["1", "Num+1", "Ctrl+1", "F2", "H"], DRIVE)
    assert keymap.action_for(press(Qt.Key.Key_1)) == "1"
    assert keymap.action_for(press(Qt.Key.Key_1, NUM)) == "2"
    assert keymap.action_for(press(Qt.Key.Key_1, Qt.KeyboardModifier.ControlModifier)) == "3"
    assert keymap.action_for(press(Qt.Key.Key_F2)) == "4"
    assert keymap.action_for(press(ord("Р"))) == "5"  # H with the Russian layout
    assert keymap.action_for(press(Qt.Key.Key_2)) is None


@pytest.mark.parametrize(
    ("name", "fragment"),
    [
        ("W", "занята управлением (вперёд)"),
        ("Ctrl+A", "занята управлением (влево)"),
        ("Ц", "занята управлением (вперёд)"),
        ("Space", "стоп"),
        ("Esc", "аварийная остановка"),
        ("F1", "сочетание самой программы"),
        ("Ctrl+R", "сочетание самой программы"),
        ("nonsense", "не удалось распознать"),
    ],
)
def test_refused_button_keys(qapp, name, fragment):
    assert fragment in button_key_problem(name, DRIVE)


def test_allowed_button_keys(qapp):
    for name in ("1", "Num+1", "H", "F2", "Shift+F1", "Ctrl+L"):
        assert button_key_problem(name, DRIVE) is None


def test_duplicate_button_keys(qapp):
    with pytest.raises(KeyBindingError) as info:
        button_keymap(["1", "", "1"], DRIVE)
    assert info.value.where == "button[3].key"


def test_recording_a_key(qapp):
    assert key_from_event(press(Qt.Key.Key_1, NUM)) == "Num+1"
    assert key_from_event(press(Qt.Key.Key_L, Qt.KeyboardModifier.ControlModifier)) == "Ctrl+L"
    assert key_from_event(press(ord("Ц"))) == "W"
    assert key_from_event(press(Qt.Key.Key_Shift, Qt.KeyboardModifier.ShiftModifier)) is None

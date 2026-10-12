"""Smoke tests of the main window (offscreen), including a loopback session."""

import shutil

import pytest
from PyQt6.QtCore import QEvent, QSettings, Qt
from PyQt6.QtGui import QKeyEvent
from PyQt6.QtWidgets import QApplication

from rc_controller.gui import main_window as main_window_module
from rc_controller.gui.button_panel import ButtonDialog
from rc_controller.gui.help_window import HelpWindow, profile_markdown
from rc_controller.gui.main_window import MainWindow
from rc_controller.paths import help_dir
from rc_controller.protocol.commands import decode_reply, encode_command
from rc_controller.protocol.profile import ButtonSpec, load_profile
from rc_controller.runtime.link import LinkState, ReplyEvent

from .conftest import DEFAULT_PROFILE


@pytest.fixture
def window(qtbot, tmp_path, monkeypatch):
    # A copy of the profiles, so saving buttons never touches the real default.toml.
    profiles = tmp_path / "profiles"
    profiles.mkdir()
    shutil.copy(DEFAULT_PROFILE, profiles / "default.toml")
    monkeypatch.setattr(main_window_module, "profiles_dir", lambda: profiles)
    monkeypatch.setattr(main_window_module, "logs_dir", lambda: tmp_path / "logs")
    monkeypatch.setattr(main_window_module, "macros_dir", lambda: tmp_path / "macros")
    settings = QSettings(str(tmp_path / "settings.ini"), QSettings.Format.IniFormat)
    win = MainWindow(settings)
    qtbot.addWidget(win)
    win.show()
    qtbot.waitExposed(win)
    win.activateWindow()
    win.drive_panel.setFocus()
    yield win
    if win.transport.is_open:
        win.transport.close()


def test_window_builds(window):
    assert window.tabs.count() == 4
    assert window.profile.name in window.windowTitle()
    assert window.connection_bar.baudrate() == 19200
    assert window.connection_bar.kind_badge.text() == "—"


def test_keyboard_drives_and_releases(qtbot, window):
    qtbot.keyPress(window.drive_panel, Qt.Key.Key_W)
    qtbot.waitUntil(lambda: window.drive.output.values.speed > 0)
    assert window.drive.held == frozenset({"forward"})
    qtbot.keyRelease(window.drive_panel, Qt.Key.Key_W)
    qtbot.waitUntil(lambda: window.drive.output.values.speed == 0, timeout=2000)


def test_russian_layout_key_still_drives(qtbot, window):
    def send(kind):
        # Physical W with the Russian layout active: Qt reports the key as "Ц".
        event = QKeyEvent(kind, ord("Ц"), Qt.KeyboardModifier.NoModifier, "ц")
        QApplication.sendEvent(window.drive_panel, event)

    send(QEvent.Type.KeyPress)
    assert window.drive.held == frozenset({"forward"})
    send(QEvent.Type.KeyRelease)
    assert window.drive.held == frozenset()


def test_typing_in_terminal_does_not_drive(qtbot, window):
    window.tabs.setCurrentWidget(window.terminal)
    window.terminal.input.setFocus()
    qtbot.waitUntil(lambda: window.terminal.input.hasFocus())
    qtbot.keyClicks(window.terminal.input, "wasd1")
    assert window.terminal.input.text() == "wasd1"
    assert window.drive.held == frozenset()
    assert not window.statusBar().currentMessage()  # "1" was typed, not sent by the button pad
    qtbot.keyClick(window.terminal.input, Qt.Key.Key_Escape)  # Esc hands the keyboard back
    assert not window.terminal.input.hasFocus()


def test_loopback_session(qtbot, window):
    bar = window.connection_bar
    bar.port_combo.setEditText("loop://")
    qtbot.mouseClick(bar.connect_button, Qt.MouseButton.LeftButton)
    qtbot.waitUntil(lambda: window.link.state == LinkState.OPEN, timeout=3000)
    assert bar.kind_badge.text() == "Петля"
    assert bar.connect_button.text() == "Отключить"

    window.tabs.setCurrentWidget(window.terminal)
    window.terminal.input.setFocus()
    window.terminal.input.setText("GET_TEL")
    qtbot.keyClick(window.terminal.input, Qt.Key.Key_Return)
    # loop:// sends the packet straight back: the app must recognise its own echo.
    qtbot.waitUntil(lambda: window.link.state == LinkState.OK, timeout=3000)
    assert any(e.status == "эхо" for e in window.log_panel.model.entries)
    assert "GET_TEL" in window.terminal.output.toPlainText()

    qtbot.mouseClick(bar.connect_button, Qt.MouseButton.LeftButton)
    qtbot.waitUntil(lambda: window.link.state == LinkState.CLOSED, timeout=3000)
    assert window.session_log.path is not None and window.session_log.path.exists()


def test_help_pages(qtbot, profile):
    help_window = HelpWindow(help_dir(), profile)
    qtbot.addWidget(help_window)
    titles = [help_window.pages.item(i).text() for i in range(help_window.pages.count())]
    assert titles[-1] == "Команды текущего профиля"
    assert len(titles) > 1
    text = profile_markdown(profile)
    assert "`SS_SA`" in text and "0x03" in text and "CRC-8/MAXIM-DOW" in text
    assert "| Свет вкл | `LED 0` | 1 |" in text


def test_typed_percentages_apply_and_return_to_driving(qtbot, window):
    panel = window.drive_panel
    spin = panel.throttle_sens.spin
    spin.setFocus()
    qtbot.waitUntil(spin.hasFocus)
    spin.selectAll()
    qtbot.keyClicks(spin, "150")
    assert window.drive._throttle_gain == 1.0  # nothing applied mid-typing
    qtbot.keyClick(spin, Qt.Key.Key_Return)
    assert window.drive._throttle_gain == 1.5
    assert panel.throttle_sens.slider.value() == 150
    assert window.settings.value("sensitivity/throttle") == 150
    assert panel.hasFocus()  # Enter hands the keyboard back to driving

    panel.speed_limit.slider.setValue(40)  # dragging the slider updates the box
    assert panel.speed_limit.spin.value() == 40
    assert window.drive.speed_limit == 0.4


def connect_loopback(qtbot, window):
    window.connection_bar.port_combo.setEditText("loop://")
    qtbot.mouseClick(window.connection_bar.connect_button, Qt.MouseButton.LeftButton)
    qtbot.waitUntil(lambda: window.link.state == LinkState.OPEN, timeout=3000)
    window.drive_panel.setFocus()  # the click left focus on the connect button
    qtbot.waitUntil(window.drive_panel.hasFocus)


def button_entries(window):
    return [e for e in window.log_panel.model.entries if e.source == "button" and e.direction == "tx"]


def test_button_pad_by_key_and_click(qtbot, window):
    assert len(window.button_panel.pad_buttons) == 4
    connect_loopback(qtbot, window)

    qtbot.keyClick(window.drive_panel, Qt.Key.Key_1)
    qtbot.waitUntil(lambda: len(button_entries(window)) == 1)
    assert button_entries(window)[0].text == "LED 0"

    qtbot.mouseClick(window.button_panel.pad_buttons[2], Qt.MouseButton.LeftButton)
    qtbot.waitUntil(lambda: len(button_entries(window)) == 2)
    assert button_entries(window)[1].text == "GET_TEL"
    assert window.drive.held == frozenset()


def test_button_without_connection_says_so(qtbot, window):
    qtbot.keyClick(window.drive_panel, Qt.Key.Key_2)
    assert "порт не открыт" in window.statusBar().currentMessage()


def test_edited_buttons_are_saved_to_the_profile(qtbot, window):
    buttons = (*window.profile.buttons[:2], ButtonSpec(("SS_SA 0 0", "LED 1"), "Всё", "Num+5"))
    window.button_panel.changed.emit(buttons)

    assert load_profile(window.profile_path).buttons == buttons
    assert window.profile.buttons == buttons
    assert [b.text() for b in window.button_panel.pad_buttons] == ["Свет вкл\n1", "Свет выкл\n2", "Всё\nNum+5"]

    connect_loopback(qtbot, window)
    qtbot.keyClick(window.drive_panel, Qt.Key.Key_5, Qt.KeyboardModifier.KeypadModifier)
    qtbot.waitUntil(lambda: len(button_entries(window)) == 2)
    assert [e.text for e in button_entries(window)] == ["SS_SA 0 0", "LED 1"]
    qtbot.keyClick(window.drive_panel, Qt.Key.Key_3)  # no longer bound
    qtbot.wait(50)
    assert len(button_entries(window)) == 2


def telemetry_event(profile, data):
    command = encode_command(profile, "GET_TEL")
    return ReplyEvent(command, decode_reply(profile, command.spec, bytes([0]) + data))


def test_telemetry_panel(qtbot, window):
    panel = window.telemetry_panel
    assert panel.hint.isVisible() and not panel.tree.isVisible()

    # PITCH = 45°, BAT_LVL = 78.12 %, VALID 0xBE: PITCH not trustworthy.
    data = bytes([5, 0x10, 0x00, 0x00, 0x40]) + bytes(8) + bytes([200, 0xBE])
    window.link.reply_received.emit(telemetry_event(window.profile, data))
    assert panel.tree.isVisible() and not panel.hint.isVisible()
    group = panel.tree.topLevelItem(0)
    assert group.text(0) == "GET_TEL" and "с назад" in group.text(1)
    rows = {group.child(i).text(0): group.child(i) for i in range(group.childCount())}
    assert "VALID" not in rows  # the mask is shown by greying out, not as a number
    assert rows["PITCH"].text(1) == "45°"
    assert rows["BAT_LVL"].text(1) == "78.12 %"
    assert "недостоверно" in rows["PITCH"].toolTip(1)
    assert "недостоверно" not in rows["SPEED"].toolTip(1)

    # The next reply updates the same rows in place.
    window.link.reply_received.emit(telemetry_event(window.profile, bytes([6]) + bytes(13) + bytes([0xFE])))
    assert panel.tree.topLevelItemCount() == 1
    assert rows["PITCH"].text(1) == "0°"

    connect_loopback(qtbot, window)  # a new session starts with an empty panel
    assert panel.tree.topLevelItemCount() == 0 and panel.hint.isVisible()


def test_button_dialog_validation(qtbot, profile):
    dialog = ButtonDialog(profile, list(profile.buttons))
    qtbot.addWidget(dialog)
    dialog.command.setText("HORN 5")
    assert "неизвестная команда" in dialog.problem()
    dialog.command.setText("LED 0; SET_SPEED 0")
    assert dialog.problem() == ""
    dialog.key.setText("W")
    assert "управлением" in dialog.problem()
    dialog.key.setText("1")
    assert "уже у кнопки «Свет вкл»" in dialog.problem()
    dialog.key.setText("Num+1")
    assert dialog.problem() == ""
    assert dialog.spec() == ButtonSpec(("LED 0", "SET_SPEED 0"), "", "Num+1")

"""Button pad: user-defined buttons that send protocol commands, each optionally on a key."""

from __future__ import annotations

from PyQt6.QtCore import QPoint, Qt, QTimer, pyqtSignal
from PyQt6.QtGui import QKeyEvent
from PyQt6.QtWidgets import (
    QCompleter,
    QDialog,
    QDialogButtonBox,
    QFormLayout,
    QGridLayout,
    QGroupBox,
    QHBoxLayout,
    QLabel,
    QLineEdit,
    QMenu,
    QMessageBox,
    QPushButton,
    QSizePolicy,
    QVBoxLayout,
    QWidget,
)

from ..protocol.commands import CommandError, encode_command
from ..protocol.profile import ButtonSpec, Profile
from .keyboard import button_key_problem, key_from_event, same_key
from .widgets import GREY, RED

COLUMNS = 3
MAX_LABEL = 14
FLASH_MS = 150


def split_commands(text: str) -> tuple[str, ...]:
    return tuple(part.strip() for part in text.split(";") if part.strip())


class KeyCaptureEdit(QLineEdit):
    """Shows a key name; the next key pressed while it has focus replaces it."""

    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.setReadOnly(True)
        self.setPlaceholderText("щёлкните здесь и нажмите клавишу")

    def keyPressEvent(self, event: QKeyEvent) -> None:  # noqa: N802
        key = event.key()
        if key == Qt.Key.Key_Escape or (key == Qt.Key.Key_Return and not event.modifiers()):
            event.ignore()  # the dialog's Cancel / OK
            return
        if key in (Qt.Key.Key_Backspace, Qt.Key.Key_Delete) and not event.modifiers():
            self.clear()
            return
        name = key_from_event(event)
        if name:
            self.setText(name)


class ButtonDialog(QDialog):
    def __init__(
        self, profile: Profile, others: list[ButtonSpec], spec: ButtonSpec | None = None, parent: QWidget | None = None
    ) -> None:
        super().__init__(parent)
        self.setWindowTitle("Изменить кнопку" if spec else "Новая кнопка")
        self.setWindowFlag(Qt.WindowType.WindowContextHelpButtonHint, False)
        self.setMinimumWidth(460)
        self._profile = profile
        self._others = others

        self.label = QLineEdit(spec.label if spec else "")
        self.label.setPlaceholderText("необязательно — по умолчанию сама команда")
        self.command = QLineEdit("; ".join(spec.command) if spec else "")
        self.command.setPlaceholderText("LED 0")
        completer = QCompleter([c.name for c in profile.commands], self)
        completer.setCaseSensitivity(Qt.CaseSensitivity.CaseInsensitive)
        self.command.setCompleter(completer)
        self.key = KeyCaptureEdit()
        self.key.setText(spec.key if spec else "")
        clear_key = QPushButton("Без клавиши")
        clear_key.clicked.connect(self.key.clear)
        key_row = QHBoxLayout()
        key_row.addWidget(self.key, 1)
        key_row.addWidget(clear_key)

        hint = QLabel(
            "Команда — как в терминале: <code>LED 0</code>, <code>SS_SA 50 0</code>, <code>0x05 1 2</code>. "
            "Несколько команд — через <code>;</code>.<br>"
            "Клавиша — любая, кроме клавиш управления и Esc: 1, H, F2, Num+1, Ctrl+L…"
        )
        hint.setWordWrap(True)
        hint.setStyleSheet(f"color: {GREY};")
        self.error = QLabel()
        self.error.setWordWrap(True)
        self.error.setStyleSheet(f"color: {RED};")

        form = QFormLayout()
        form.addRow("Надпись:", self.label)
        form.addRow("Команда:", self.command)
        form.addRow("Клавиша:", key_row)

        self.buttons = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        self.buttons.button(QDialogButtonBox.StandardButton.Ok).setText("Сохранить")
        self.buttons.button(QDialogButtonBox.StandardButton.Cancel).setText("Отмена")
        self.buttons.accepted.connect(self.accept)
        self.buttons.rejected.connect(self.reject)

        layout = QVBoxLayout(self)
        layout.addLayout(form)
        layout.addWidget(hint)
        layout.addWidget(self.error)
        layout.addWidget(self.buttons)

        for edit in (self.label, self.command, self.key):
            edit.textChanged.connect(self._validate)
        self._validate()

    def spec(self) -> ButtonSpec:
        return ButtonSpec(
            command=split_commands(self.command.text()),
            label=self.label.text().strip(),
            key=self.key.text().strip(),
        )

    def problem(self) -> str:
        spec = self.spec()
        if not spec.command:
            return "Введите команду."
        for line in spec.command:
            try:
                encode_command(self._profile, line)
            except CommandError as exc:
                return f"Команда «{line}»: {exc}."
        if spec.key:
            problem = button_key_problem(spec.key, self._profile.keys.as_dict())
            if problem:
                return f"{problem[:1].upper()}{problem[1:]}."
            for other in self._others:
                if other.key and same_key(other.key, spec.key):
                    return f"Клавиша {spec.key} уже у кнопки «{other.title}»."
        return ""

    def _validate(self) -> None:
        problem = self.problem()
        self.error.setText(problem)
        self.buttons.button(QDialogButtonBox.StandardButton.Ok).setEnabled(not problem)


class PadButton(QPushButton):
    def __init__(self, spec: ButtonSpec, parent: QWidget | None = None) -> None:
        title = spec.title if len(spec.title) <= MAX_LABEL else spec.title[: MAX_LABEL - 1] + "…"
        super().__init__(f"{title}\n{spec.key}" if spec.key else title, parent)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)  # the keyboard stays with driving
        self.setMinimumHeight(52)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Fixed)
        self.setContextMenuPolicy(Qt.ContextMenuPolicy.CustomContextMenu)
        tip = "\n".join(spec.command)
        if spec.label:
            tip = f"{spec.label}\n{tip}"
        self.setToolTip(tip + (f"\nКлавиша: {spec.key}" if spec.key else "\nБез клавиши"))
        # A child timer dies with the button, which is rebuilt whenever the buttons change.
        self._release = QTimer(self)
        self._release.setSingleShot(True)
        self._release.setInterval(FLASH_MS)
        self._release.timeout.connect(lambda: self.setDown(False))

    def flash(self) -> None:
        self.setDown(True)
        self._release.start()


class ButtonPanel(QWidget):
    triggered = pyqtSignal(int)  # index of the button pressed
    changed = pyqtSignal(object)  # tuple[ButtonSpec, ...] after an edit

    def __init__(self, profile: Profile, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._profile = profile
        self.pad_buttons: list[PadButton] = []

        self._grid = QGridLayout()
        self._grid.setSpacing(4)
        self.empty_label = QLabel("Кнопок пока нет. «Добавить» — вывести любую команду на кнопку и клавишу.")
        self.empty_label.setWordWrap(True)
        self.empty_label.setStyleSheet(f"color: {GREY};")
        self.add_button = QPushButton("＋ Добавить")
        self.add_button.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.add_button.clicked.connect(self._add)
        hint = QLabel("Правый щелчок по кнопке — изменить, переставить, удалить.")
        hint.setWordWrap(True)
        hint.setStyleSheet(f"color: {GREY};")

        box = QGroupBox("Кнопки")
        inner = QVBoxLayout(box)
        inner.addLayout(self._grid)
        inner.addWidget(self.empty_label)
        inner.addWidget(self.add_button)
        inner.addWidget(hint)

        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(box)

        self.set_profile(profile)

    @property
    def buttons(self) -> tuple[ButtonSpec, ...]:
        return self._profile.buttons

    def set_profile(self, profile: Profile) -> None:
        self._profile = profile
        for button in self.pad_buttons:
            self._grid.removeWidget(button)
            button.deleteLater()
        self.pad_buttons = []
        for index, spec in enumerate(profile.buttons):
            button = PadButton(spec)
            button.clicked.connect(lambda _=False, i=index: self.triggered.emit(i))
            button.customContextMenuRequested.connect(lambda pos, i=index: self._menu(i, pos))
            self._grid.addWidget(button, index // COLUMNS, index % COLUMNS)
            self.pad_buttons.append(button)
        self.empty_label.setVisible(not profile.buttons)

    def flash(self, index: int) -> None:
        if 0 <= index < len(self.pad_buttons):
            self.pad_buttons[index].flash()

    # ------------------------------------------------------------------ editing

    def _menu(self, index: int, pos: QPoint) -> None:
        menu = QMenu(self)
        menu.addAction("Изменить…", lambda: self._edit(index))
        left = menu.addAction("Переместить назад", lambda: self._move(index, -1))
        left.setEnabled(index > 0)
        right = menu.addAction("Переместить вперёд", lambda: self._move(index, 1))
        right.setEnabled(index < len(self.buttons) - 1)
        menu.addSeparator()
        menu.addAction("Удалить", lambda: self._delete(index))
        menu.exec(self.pad_buttons[index].mapToGlobal(pos))

    def _add(self) -> None:
        dialog = ButtonDialog(self._profile, list(self.buttons), parent=self)
        if dialog.exec() == QDialog.DialogCode.Accepted:
            self.changed.emit((*self.buttons, dialog.spec()))

    def _edit(self, index: int) -> None:
        buttons = list(self.buttons)
        others = buttons[:index] + buttons[index + 1 :]
        dialog = ButtonDialog(self._profile, others, buttons[index], parent=self)
        if dialog.exec() == QDialog.DialogCode.Accepted and dialog.spec() != buttons[index]:
            buttons[index] = dialog.spec()
            self.changed.emit(tuple(buttons))

    def _move(self, index: int, delta: int) -> None:
        buttons = list(self.buttons)
        target = index + delta
        if 0 <= target < len(buttons):
            buttons[index], buttons[target] = buttons[target], buttons[index]
            self.changed.emit(tuple(buttons))

    def _delete(self, index: int) -> None:
        title = self.buttons[index].title
        if QMessageBox.question(self, "Удалить кнопку", f"Удалить кнопку «{title}»?") == QMessageBox.StandardButton.Yes:
            self.changed.emit(self.buttons[:index] + self.buttons[index + 1 :])

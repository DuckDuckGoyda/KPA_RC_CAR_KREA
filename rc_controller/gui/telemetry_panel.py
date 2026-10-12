"""Telemetry panel: the latest decoded reply of each command, readable at a glance."""

from __future__ import annotations

from datetime import datetime

from PyQt6.QtCore import Qt, QTimer
from PyQt6.QtGui import QBrush, QColor, QFont
from PyQt6.QtWidgets import QGroupBox, QLabel, QTreeWidget, QTreeWidgetItem, QVBoxLayout, QWidget

from ..runtime.link import ReplyEvent
from .widgets import GREY

STALE_S = 3.0
AGE_TICK_MS = 500

HINT = (
    "Здесь появятся данные из ответов машинки, например на GET_TEL. "
    "Включите «Опрос связи» — запрос будет уходить раз в секунду."
)


class TelemetryPanel(QWidget):
    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self._groups: dict[str, QTreeWidgetItem] = {}
        self._times: dict[str, datetime] = {}

        self.hint = QLabel(HINT)
        self.hint.setWordWrap(True)
        self.hint.setStyleSheet(f"color: {GREY};")

        self.tree = QTreeWidget()
        self.tree.setColumnCount(2)
        self.tree.setHeaderHidden(True)
        self.tree.setIndentation(10)
        self.tree.setRootIsDecorated(False)
        self.tree.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        self.tree.setSelectionMode(QTreeWidget.SelectionMode.NoSelection)
        self.tree.header().setStretchLastSection(True)
        self.tree.hide()

        box = QGroupBox("Телеметрия")
        inner = QVBoxLayout(box)
        inner.addWidget(self.hint)
        inner.addWidget(self.tree, 1)
        layout = QVBoxLayout(self)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(box)

        self._bold = QFont()
        self._bold.setBold(True)
        self._timer = QTimer(self)
        self._timer.setInterval(AGE_TICK_MS)
        self._timer.timeout.connect(self._update_ages)
        self._timer.start()

    def clear(self) -> None:
        self.tree.clear()
        self._groups.clear()
        self._times.clear()
        self.tree.hide()
        self.hint.show()

    def on_reply(self, event: ReplyEvent) -> None:
        values = event.info.values
        if not values:
            return
        name = event.command.name
        group = self._groups.get(name)
        if group is None:
            group = QTreeWidgetItem(self.tree, [name, ""])
            group.setFont(0, self._bold)
            group.setExpanded(True)
            self._groups[name] = group
        self._times[name] = event.time

        mask_name = next((v.spec.name for v in values if v.spec.valid_mask), "")
        shown = [v for v in values if not v.spec.valid_mask]
        while group.childCount() > len(shown):
            group.removeChild(group.child(group.childCount() - 1))
        for index, value in enumerate(shown):
            item = group.child(index) if index < group.childCount() else QTreeWidgetItem(group)
            item.setText(0, value.spec.name)
            item.setText(1, value.text)
            item.setTextAlignment(1, Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
            tip = value.spec.description or value.spec.name
            brush = QBrush()
            if value.valid is False:
                tip += f"\nнедостоверно: бит {value.spec.valid_bit} в {mask_name} = 0"
                brush = QBrush(QColor(GREY))
            for column in (0, 1):
                item.setToolTip(column, tip)
                item.setForeground(column, brush)
        group.setToolTip(0, "ответ пришёл после таймаута" if event.late else "")

        self.tree.resizeColumnToContents(0)
        self.hint.hide()
        self.tree.show()
        self._update_ages()

    def _update_ages(self) -> None:
        now = datetime.now()
        for name, group in self._groups.items():
            age = (now - self._times[name]).total_seconds()
            text = f"{age:.1f} с назад".replace(".", ",") if age < 60 else f"{self._times[name]:%H:%M:%S}"
            group.setText(1, text)
            group.setTextAlignment(1, Qt.AlignmentFlag.AlignRight | Qt.AlignmentFlag.AlignVCenter)
            group.setForeground(1, QBrush(QColor(GREY)) if age > STALE_S else QBrush())

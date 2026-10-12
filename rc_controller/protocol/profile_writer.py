"""Saving the button pad back into a profile file.

Profiles are hand-edited and full of comments, so the file is never
re-serialised as a whole. Only the ``[[button]]`` blocks are replaced: the
new blocks go where the first old one was (or at the end of the file), and
everything else, comments included, stays byte for byte. The result is parsed
again before it is written, and refused if anything but the buttons changed.
"""

from __future__ import annotations

import codecs
import json
import os
import re
from dataclasses import replace
from pathlib import Path

from .profile import ButtonSpec, ProfileError, parse_profile_text

_HEADER = re.compile(r"^\s*\[(\[)?\s*([A-Za-z0-9_.\-\"' ]+?)\s*\](\])?\s*(#.*)?$")


def _toml_str(value: str) -> str:
    # JSON string escapes are a subset of TOML basic-string escapes.
    return json.dumps(value, ensure_ascii=False)


def render_buttons(buttons: tuple[ButtonSpec, ...] | list[ButtonSpec], newline: str = "\n") -> str:
    blocks = []
    for button in buttons:
        lines = ["[[button]]"]
        if button.label:
            lines.append(f"label = {_toml_str(button.label)}")
        if len(button.command) == 1:
            lines.append(f"command = {_toml_str(button.command[0])}")
        else:
            lines.append(f"command = [{', '.join(_toml_str(c) for c in button.command)}]")
        if button.key:
            lines.append(f"key = {_toml_str(button.key)}")
        blocks.append(newline.join(lines) + newline)
    return newline.join(blocks)


def _is_blank(line: str) -> bool:
    return not line.strip()


def _button_blocks(lines: list[str]) -> list[tuple[int, int]]:
    """(start, end) line ranges of the [[button]] tables, end exclusive.

    A block runs to the next table header, minus the comments and blank lines
    right before that header (they introduce the next section), plus the blank
    lines that follow the block itself.
    """
    headers = [i for i, line in enumerate(lines) if _HEADER.match(line)]
    blocks = []
    for n, start in enumerate(headers):
        match = _HEADER.match(lines[start])
        assert match is not None
        if not (match.group(1) and match.group(3) and match.group(2) == "button"):
            continue
        end = headers[n + 1] if n + 1 < len(headers) else len(lines)
        while end > start + 1 and (_is_blank(lines[end - 1]) or lines[end - 1].lstrip().startswith("#")):
            end -= 1
        while end < len(lines) and _is_blank(lines[end]):
            end += 1
        blocks.append((start, end))
    return blocks


def replace_buttons(text: str, buttons: tuple[ButtonSpec, ...] | list[ButtonSpec]) -> str:
    newline = "\r\n" if "\r\n" in text else "\n"
    lines = text.splitlines(keepends=True)
    rendered = render_buttons(buttons, newline)
    blocks = _button_blocks(lines)

    if not blocks:
        if not rendered:
            return text
        if lines and not lines[-1].endswith(("\n", "\r")):
            lines[-1] += newline
        if lines and not _is_blank(lines[-1]):
            lines.append(newline)
        return "".join(lines) + rendered

    removed = {i for start, end in blocks for i in range(start, end)}
    out: list[str] = []
    insert_at: int | None = None
    for i, line in enumerate(lines):
        if i in removed:
            if insert_at is None and rendered:
                out.append(rendered)
                insert_at = len(out)
            continue
        out.append(line)
    # Keep a blank line between the buttons and whatever section follows them.
    if insert_at is not None and insert_at < len(out) and not _is_blank(out[insert_at]):
        out.insert(insert_at, newline)
    return "".join(out)


def save_buttons(path: str | Path, buttons: tuple[ButtonSpec, ...] | list[ButtonSpec]) -> None:
    """Replace the profile's buttons on disk. Raises ProfileError and leaves the file alone on any problem."""
    path = Path(path)
    buttons = tuple(buttons)
    try:
        raw = path.read_bytes()
    except OSError as exc:
        raise ProfileError(f"не удалось прочитать файл {path}: {exc}") from exc
    bom = raw.startswith(codecs.BOM_UTF8)
    text = raw.decode("utf-8-sig")

    try:
        old = parse_profile_text(text, source=str(path))
    except ProfileError as exc:
        raise ProfileError(f"файл профиля сейчас с ошибкой, кнопки не сохранены: {exc}") from None
    new_text = replace_buttons(text, buttons)
    new = parse_profile_text(new_text, source=str(path))
    if new.buttons != buttons or replace(new, buttons=()) != replace(old, buttons=()):
        raise ProfileError(
            "не удалось аккуратно записать кнопки в этот файл профиля — "
            "добавьте их вручную блоками [[button]] (см. справку, раздел «Профиль»)"
        )

    tmp = path.with_name(path.name + ".tmp")
    try:
        tmp.write_bytes((codecs.BOM_UTF8 if bom else b"") + new_text.encode("utf-8"))
        os.replace(tmp, path)
    except OSError as exc:
        tmp.unlink(missing_ok=True)
        raise ProfileError(f"не удалось записать файл {path}: {exc}") from exc

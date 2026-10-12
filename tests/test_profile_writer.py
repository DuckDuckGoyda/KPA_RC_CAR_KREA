import shutil
from dataclasses import replace

import pytest

from rc_controller.protocol.profile import ButtonSpec, ProfileError, load_profile
from rc_controller.protocol.profile_writer import replace_buttons, save_buttons

from .conftest import DEFAULT_PROFILE

HORN = ButtonSpec(command=("SS_SA 0 0", "LED 1"), label='Всё "стоп"', key="Num+5")


@pytest.fixture
def profile_file(tmp_path):
    path = tmp_path / "default.toml"
    shutil.copy(DEFAULT_PROFILE, path)
    return path


def test_saving_the_same_buttons_changes_nothing(profile_file):
    before = profile_file.read_bytes()
    save_buttons(profile_file, load_profile(profile_file).buttons)
    assert profile_file.read_bytes() == before


def test_edit_keeps_everything_else(profile_file):
    old = load_profile(profile_file)
    text_before = profile_file.read_text(encoding="utf-8")
    buttons = (old.buttons[1], HORN)
    save_buttons(profile_file, buttons)

    new = load_profile(profile_file)
    assert new.buttons == buttons
    assert replace(new, buttons=()) == replace(old, buttons=())
    text = profile_file.read_text(encoding="utf-8")
    # Comments outside the [[button]] blocks survive.
    for line in text_before.splitlines():
        if line.startswith("#"):
            assert line in text
    assert 'label = "Всё \\"стоп\\""' in text
    assert 'command = ["SS_SA 0 0", "LED 1"]' in text


def test_remove_all_then_add_again(profile_file):
    save_buttons(profile_file, ())
    assert "\n[[button]]" not in profile_file.read_text(encoding="utf-8")
    assert load_profile(profile_file).buttons == ()
    save_buttons(profile_file, (HORN,))
    assert load_profile(profile_file).buttons == (HORN,)


def test_blocks_in_the_middle_of_a_file():
    text = (
        '[[command]]\nname = "LED"\ncode = 0xFE\nparams = [{ name = "s", type = "uint8" }]\n\n'
        '[[button]]\ncommand = "LED 0"\n\n'
        "# ---- keys\n"
        '[keys]\nforward = "W"\n'
    )
    result = replace_buttons(text, [ButtonSpec(("LED 1",), key="2")])
    assert result == (
        '[[command]]\nname = "LED"\ncode = 0xFE\nparams = [{ name = "s", type = "uint8" }]\n\n'
        '[[button]]\ncommand = "LED 1"\nkey = "2"\n\n'
        "# ---- keys\n"
        '[keys]\nforward = "W"\n'
    )


def test_line_endings_are_kept():
    text = '[profile]\r\nname = "x"\r\n'
    result = replace_buttons(text, [ButtonSpec(("A",))])
    assert result == '[profile]\r\nname = "x"\r\n\r\n[[button]]\r\ncommand = "A"\r\n'


def test_broken_file_is_left_alone(profile_file):
    profile_file.write_text("[link\n", encoding="utf-8")
    with pytest.raises(ProfileError, match="кнопки не сохранены"):
        save_buttons(profile_file, (HORN,))
    assert profile_file.read_text(encoding="utf-8") == "[link\n"


def test_invalid_button_is_not_written(profile_file):
    before = profile_file.read_bytes()
    with pytest.raises(ProfileError, match="неизвестная команда"):
        save_buttons(profile_file, (ButtonSpec(("HORN 5",)),))
    assert profile_file.read_bytes() == before

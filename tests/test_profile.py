import tomllib

import pytest

from rc_controller.protocol.profile import ProfileError, parse_profile

from .conftest import DEFAULT_PROFILE


def default_data() -> dict:
    return tomllib.loads(DEFAULT_PROFILE.read_text(encoding="utf-8"))


def test_default_profile_loads(profile):
    assert profile.find("ss_sa").code == 0x03
    assert profile.by_code(0x04).name == "GET_TEL"
    assert profile.packet.sync == b"\xac\x53"
    assert profile.packet.crc.name == "CRC-8/MAXIM-DOW"
    assert profile.link.baudrate == 19200
    assert profile.ack_text(2) == "ошибка CRC"


def test_minimal_profile_uses_defaults():
    profile = parse_profile({"command": [{"name": "PING", "code": 1}]})
    assert profile.link.baudrate == 19200
    assert profile.drive.command == ()


def test_unknown_key_is_reported():
    data = default_data()
    data["link"]["keepalive_comand"] = "GET_TEL"
    with pytest.raises(ProfileError, match="keepalive_comand"):
        parse_profile(data)


def test_bad_param_type_is_reported():
    data = default_data()
    data["command"][0]["params"][0]["type"] = "int9"
    with pytest.raises(ProfileError, match=r"command\[1\]\.params\[1\]\.type"):
        parse_profile(data)


def test_duplicate_codes_rejected():
    data = default_data()
    data["command"][1]["code"] = data["command"][0]["code"]
    with pytest.raises(ProfileError, match="код 0x01"):
        parse_profile(data)


def test_drive_template_checked_against_ranges():
    data = default_data()
    data["drive"]["max_speed"] = 200  # SS_SA speed is int8 -127..127
    with pytest.raises(ProfileError, match=r"drive\.command"):
        parse_profile(data)


def test_drive_template_unknown_command():
    data = default_data()
    data["drive"]["stop"] = ["HALT"]
    with pytest.raises(ProfileError, match="HALT"):
        parse_profile(data)


def test_custom_crc_table():
    data = default_data()
    data["packet"]["crc"] = {"poly": 0x07}
    profile = parse_profile(data)
    assert profile.packet.crc.check == 0xF4


def test_brake_defaults_to_stop():
    data = default_data()
    del data["drive"]["brake"]
    assert parse_profile(data).drive.brake == ("SS_SA 0 0",)


def test_validity_bits_need_a_mask():
    data = default_data()
    telemetry = next(c for c in data["command"] if c["name"] == "GET_TEL")
    telemetry["reply"][-1]["valid_mask"] = False
    with pytest.raises(ProfileError, match=r"reply\[2\]\.valid_bit: нет поля с valid_mask"):
        parse_profile(data)
    telemetry["reply"][-1]["valid_mask"] = True
    telemetry["reply"][1]["valid_bit"] = 8  # the mask is a single byte
    with pytest.raises(ProfileError, match="нет бита 8"):
        parse_profile(data)


def test_default_buttons(profile):
    assert [b.key for b in profile.buttons] == ["1", "2", "3", "4"]
    assert profile.buttons[0].command == ("LED 0",)
    assert profile.buttons[0].title == "Свет вкл"


def test_button_command_list_and_title_fallback():
    profile = parse_profile(
        {
            "command": [{"name": "PING", "code": 1}, {"name": "PONG", "code": 2}],
            "button": [{"command": ["PING", " PONG "]}],
        }
    )
    assert profile.buttons[0].command == ("PING", "PONG")
    assert profile.buttons[0].title == "PING; PONG"


def test_button_command_is_checked_against_profile():
    data = default_data()
    data["button"][1]["command"] = "HORN 5"
    with pytest.raises(ProfileError, match=r"button\[2\]\.command: неизвестная команда"):
        parse_profile(data)


def test_button_needs_a_command():
    data = default_data()
    data["button"][0]["command"] = []
    with pytest.raises(ProfileError, match=r"button\[1\]\.command"):
        parse_profile(data)

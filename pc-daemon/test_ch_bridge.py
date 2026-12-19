import sys
sys.path.insert(0, str(__import__("pathlib").Path(__file__).resolve().parent))
import ch_bridge_server as srv

SAMPLE_INI = """[audio]
whammy_sfx = 1

[offsets]
video = 0
audio = -7

[video]
framerate = 60
"""

parsed = srv.parse_settings_ini_offsets(SAMPLE_INI)
assert parsed == {"audio_offset": -7, "video_offset": 0}, f"Unexpected parse: {parsed}"

updated = srv.update_settings_ini_offsets(SAMPLE_INI, audio_offset=35, video_offset=45)
assert "[audio]\nwhammy_sfx = 1" in updated
assert "[video]\nframerate = 60" in updated
assert srv.parse_settings_ini_offsets(updated) == {"audio_offset": 35, "video_offset": 45}

# Test negative values and CRLF preservation
crlf_ini = SAMPLE_INI.replace("\n", "\r\n")
updated_crlf = srv.update_settings_ini_offsets(crlf_ini, audio_offset=-12, video_offset=15)
assert "\r\n" in updated_crlf
assert srv.parse_settings_ini_offsets(updated_crlf) == {"audio_offset": -12, "video_offset": 15}

# Test missing [offsets] section
no_sec = "[audio]\nwhammy_sfx = 1\n"
added = srv.update_settings_ini_offsets(no_sec, audio_offset=10, video_offset=20)
assert srv.parse_settings_ini_offsets(added) == {"audio_offset": 10, "video_offset": 20}

print("ALL PC DAEMON UNIT TESTS PASSED")

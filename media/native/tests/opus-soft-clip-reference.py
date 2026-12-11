from array import array
import ctypes
from ctypes.util import find_library
from pathlib import Path
import sys

path = Path(sys.argv[1])
pcm = array("f")
pcm.frombytes(path.read_bytes())
if sys.byteorder != "little":
    pcm.byteswap()

if len(pcm) != 43200 or pcm.itemsize != 4:
    raise ValueError("Expected 43200 mono Float32 frames")
name = find_library("opus")
if not name:
    raise RuntimeError("The reference fixture generator requires a system libopus")
clip = ctypes.CDLL(name).opus_pcm_soft_clip
clip.argtypes = [ctypes.POINTER(ctypes.c_float), ctypes.c_int,
                 ctypes.c_int, ctypes.POINTER(ctypes.c_float)]
clip.restype = None
state = (ctypes.c_float * 1)()
for start in range(0, len(pcm), 2880):
    packet = (ctypes.c_float * 2880).from_buffer(pcm, start * 4)
    clip(packet, 2880, 1, state)
if sys.byteorder != "little":
    pcm.byteswap()
path.write_bytes(pcm.tobytes())

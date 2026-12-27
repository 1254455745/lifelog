import os, time
from faster_whisper import WhisperModel
t=time.time()
m = WhisperModel("large-v3-turbo", device="cpu", compute_type="int8", download_root=os.path.join(os.path.dirname(os.path.abspath(__file__)), "models"))
print("model ready in %.1fs" % (time.time()-t))

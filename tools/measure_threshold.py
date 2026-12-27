"""Measures how often different match thresholds accept the wrong person, on the public LFW face set.

Same models and steps as FaceEngine.java. pip install "opencv-python<5"
Usage: python measure_threshold.py path/to/lfw   (one folder of photos per person)
"""
import os, sys, time
import cv2, numpy as np

A = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets")
PHOTOS, BUDGET = 700, 45  # photos to use, seconds
rnd = np.random.RandomState(1)
cv2.setNumThreads(3)
root = sys.argv[1]
det = cv2.FaceDetectorYN.create(os.path.join(A, "yunet.onnx"), "", (320, 320), 0.8, 0.3, 50)
rec = cv2.FaceRecognizerSF.create(os.path.join(A, "sface.onnx"), "")
t0 = time.time()
people = rnd.permutation(sorted(os.listdir(root)))
def photos():
    # people with several photos, at most 6 each, so famous people do not dominate
    for who in people:
        files = sorted(os.listdir(os.path.join(root, who)))
        if len(files) >= 3:
            for n in files[:6]: yield who, os.path.join(root, who, n)
feats, ids, missed = [], [], 0
for who, path in photos():
    if len(feats) >= PHOTOS or time.time() - t0 > BUDGET: break
    im = cv2.imread(path)
    s = 320 / max(im.shape[:2])
    sm = cv2.resize(im, None, fx=s, fy=s)
    det.setInputSize((sm.shape[1], sm.shape[0]))
    _, f = det.detect(sm)
    if f is None: missed += 1; continue
    # LFW labels the person in the middle of the photo
    f = min(f, key=lambda r: abs(r[0] + r[2] / 2 - sm.shape[1] / 2) + abs(r[1] + r[3] / 2 - sm.shape[0] / 2)).copy()
    f[:14] /= s
    v = rec.feature(rec.alignCrop(im, f)).ravel().copy()
    feats.append(v / np.linalg.norm(v)); ids.append(who)
F, y = np.array(feats), np.array(ids)
S = F @ F.T
iu = np.triu_indices(len(y), 1)
same = (y[:, None] == y[None])[iu]; s = S[iu]
print(f"{len(y)} photos, {len(set(ids))} people, {missed} faces not found, {time.time()-t0:.0f}s")
print(f"{same.sum()} same-person pairs, {(~same).sum()} different-person pairs")
for t in (0.363, 0.40, 0.45, 0.50, 0.55, 0.60):
    print(f"threshold {t:.3f}: wrong person accepted {100*(s[~same]>=t).mean():.4f}%  owner rejected (single photo) {100*(s[same]<t).mean():.1f}%")

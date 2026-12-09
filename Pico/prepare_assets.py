"""Package the shared gallery for the PICO Spatial SDK.

Writes one Gaussian resource per scene and samples its points for the reveal frontier.
"""

import json
import math
import shutil
import struct
import sys
import zipfile
from pathlib import Path

import numpy as np

try:
    import cv2
except ImportError:
    cv2 = None


SPLAT_DTYPE = np.dtype([
    ("pos", "<3f4"),
    ("scale", "<3f4"),
    ("rgba", "4u1"),
    ("rot", "4u1"),
])

PLY_FIELDS = (
    "x y z nx ny nz f_dc_0 f_dc_1 f_dc_2 opacity "
    "scale_0 scale_1 scale_2 rot_0 rot_1 rot_2 rot_3"
)
DC_BASIS = 0.28209479177387814
REVEAL_SEED_COUNT = 3600
REVEAL_FRONT_WIDTH = 0.30
REVEAL_ARRIVAL_SPAN = 1.0 - REVEAL_FRONT_WIDTH - 0.04  # 0.66, matching SplatProcessing.metal
SEED_RECORD = struct.Struct("<5fI")


def ply_header(count: int) -> bytes:
    return (
        f"ply\nformat binary_little_endian 1.0\nelement vertex {count}\n"
        + "".join(f"property float {name}\n" for name in PLY_FIELDS.split())
        + "end_header\n"
    ).encode("ascii")


def write_ply(destination: Path, vertices: np.ndarray) -> None:
    arr = np.ascontiguousarray(vertices, dtype="<f4")
    with destination.open("wb") as out:
        out.write(ply_header(arr.shape[0]))
        out.write(arr.tobytes())


def load_splat_as_ply_array(source: Path) -> np.ndarray:
    raw = source.read_bytes()
    if not raw or len(raw) % SPLAT_DTYPE.itemsize != 0:
        raise ValueError(f"Invalid SPLAT length: {source}")
    data = np.frombuffer(raw, dtype=SPLAT_DTYPE)
    count = len(data)
    out = np.zeros((count, 17), dtype="<f4")
    out[:, 0:3] = data["pos"]
    rgba = data["rgba"].astype(np.float32)
    out[:, 6:9] = (rgba[:, 0:3] / 255.0 - 0.5) / DC_BASIS
    alpha = np.clip(rgba[:, 3], 0.001, 254.999)
    out[:, 9] = np.log(alpha / (255.0 - alpha))
    out[:, 10:13] = np.log(np.maximum(data["scale"], 1e-10))
    quat = data["rot"].astype(np.float32) - 128.0
    norm = np.linalg.norm(quat, axis=1, keepdims=True)
    valid_q = norm[:, 0] > 0.0
    quat[valid_q] /= norm[valid_q]
    quat[~valid_q] = np.array([1.0, 0.0, 0.0, 0.0], dtype=np.float32)
    out[:, 13:17] = quat
    return out


def decode_webp_rgba(archive: zipfile.ZipFile, name: str) -> np.ndarray:
    if cv2 is None:
        raise RuntimeError("OpenCV (cv2) is required to decode SOG v2 WebP textures")
    buf = np.frombuffer(archive.read(name), dtype=np.uint8)
    img = cv2.imdecode(buf, cv2.IMREAD_UNCHANGED)
    if img is None:
        raise ValueError(f"Failed to decode WebP image {name}")
    if img.ndim == 2:
        img = cv2.cvtColor(img, cv2.COLOR_GRAY2RGBA)
    elif img.shape[2] == 3:
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGBA)
    else:
        img = cv2.cvtColor(img, cv2.COLOR_BGRA2RGBA)
    return img.reshape(-1, 4)


def load_sog_as_ply_array(source: Path) -> np.ndarray:
    with zipfile.ZipFile(source, "r") as zf:
        meta = json.loads(zf.read("meta.json").decode("utf-8"))
        if meta.get("version") != 2:
            raise ValueError(f"Unsupported SOG version in {source}: {meta.get('version')}")
        count = int(meta["count"])
        lo = decode_webp_rgba(zf, meta["means"]["files"][0])[:count]
        hi = decode_webp_rgba(zf, meta["means"]["files"][1])[:count]
        scales_img = decode_webp_rgba(zf, meta["scales"]["files"][0])[:count]
        quats_img = decode_webp_rgba(zf, meta["quats"]["files"][0])[:count]
        sh0_img = decode_webp_rgba(zf, meta["sh0"]["files"][0])[:count]

    out = np.zeros((count, 17), dtype="<f4")

    mins = np.array(meta["means"]["mins"], dtype=np.float32)
    maxs = np.array(meta["means"]["maxs"], dtype=np.float32)
    q16 = (hi[:, 0:3].astype(np.uint16) << 8) | lo[:, 0:3].astype(np.uint16)
    n = mins + (maxs - mins) * (q16.astype(np.float32) / 65535.0)
    pos = np.where(n < 0.0, -np.expm1(-n), np.expm1(n))
    out[:, 0:3] = pos.astype(np.float32)

    sh0_cb = np.array(meta["sh0"]["codebook"], dtype=np.float32)
    out[:, 6] = sh0_cb[sh0_img[:, 0]]
    out[:, 7] = sh0_cb[sh0_img[:, 1]]
    out[:, 8] = sh0_cb[sh0_img[:, 2]]
    alpha = np.clip(sh0_img[:, 3].astype(np.float32), 0.001, 254.999)
    out[:, 9] = np.log(alpha / (255.0 - alpha))

    scale_cb = np.array(meta["scales"]["codebook"], dtype=np.float32)
    out[:, 10] = scale_cb[scales_img[:, 0]]
    out[:, 11] = scale_cb[scales_img[:, 1]]
    out[:, 12] = scale_cb[scales_img[:, 2]]

    comp = (quats_img[:, 0:3].astype(np.float32) / 255.0 - 0.5) * math.sqrt(2.0)
    missing = np.sqrt(np.maximum(0.0, 1.0 - np.sum(comp * comp, axis=1)))
    omitted = np.clip(quats_img[:, 3].astype(np.int32) - 252, 0, 3)
    quat = np.zeros((count, 4), dtype=np.float32)
    for idx in range(4):
        mask = omitted == idx
        if not np.any(mask):
            continue
        quat[mask, idx] = missing[mask]
        slots = [c for c in range(4) if c != idx]
        for s_i, slot in enumerate(slots):
            quat[mask, slot] = comp[mask, s_i]
    out[:, 13:17] = quat
    return out


def load_ply_array(source: Path) -> np.ndarray:
    with source.open("rb") as f:
        if f.readline().strip() != b"ply" or f.readline().strip() != b"format binary_little_endian 1.0":
            raise ValueError(f"Expected binary little-endian Gaussian PLY: {source}")
        fields = []
        count = None
        element = None
        for raw in f:
            parts = raw.decode("ascii").split()
            if not parts:
                continue
            if parts[0] == "end_header":
                break
            if parts[0] == "element":
                element = parts[1]
                if count is None:
                    if element != "vertex":
                        raise ValueError(f"Expected vertex as first PLY element: {source}")
                    count = int(parts[2])
            if parts[0] == "property" and element == "vertex":
                if len(parts) != 3 or parts[1] not in ("float", "float32"):
                    raise ValueError(f"Expected float vertex properties: {source}")
                fields.append(parts[2])
        else:
            raise ValueError(f"Missing end_header in {source}")
        required = [field for field in PLY_FIELDS.split() if field not in ("nx", "ny", "nz")]
        if not count or len(fields) != len(set(fields)) or not set(required).issubset(fields):
            raise ValueError(f"Missing Gaussian vertex properties: {source}")

        # ML-SHARP PLY lacks normals and appends metadata elements after its vertices.
        data = np.fromfile(f, dtype="<f4", count=count * len(fields))
        if data.size != count * len(fields):
            raise ValueError(f"Truncated PLY vertex data: {source}")
    data = data.reshape(count, len(fields))
    out = np.zeros((count, 17), dtype="<f4")
    for index, field in enumerate(PLY_FIELDS.split()):
        if field in fields:
            out[:, index] = data[:, fields.index(field)]
    # Fully opaque/transparent source points can have infinite opacity logits.
    # Keep them at effectively the same opacity with finite shader inputs.
    opacity = out[:, PLY_FIELDS.split().index("opacity")]
    opacity[np.isposinf(opacity)] = 20.0
    opacity[np.isneginf(opacity)] = -20.0
    return out


def load_gaussian_asset(source: Path) -> np.ndarray:
    suffix = source.suffix.lower()
    if suffix == ".splat":
        return load_splat_as_ply_array(source)
    if suffix == ".sog":
        return load_sog_as_ply_array(source)
    if suffix == ".ply":
        return load_ply_array(source)
    raise ValueError(f"Unsupported Gaussian format: {source}")


def deterministic_hash(pos: np.ndarray) -> np.ndarray:
    p = np.mod(pos * 57.23 + np.array([3.1, 7.2, 1.7], dtype=np.float32), 1.0)
    p = np.mod(p * 0.3183099 + 0.1, 1.0) * 17.0
    return np.mod(p[:, 0] * p[:, 1] * p[:, 2], 1.0).astype(np.float32)


def build_reveal_assets(vertices: np.ndarray, output_dir: Path, scene_id: str) -> tuple[list[dict], str]:
    pos = vertices[:, 0:3]
    valid = (
        np.isfinite(pos).all(axis=1)
        & np.isfinite(vertices[:, 6:17]).all(axis=1)
        & (pos[:, 2] > 0.32)
    )
    pts = vertices[valid]
    if pts.shape[0] == 0:
        pts = vertices

    pos = pts[:, 0:3]
    dist = np.linalg.norm(pos, axis=1)
    r985 = float(np.percentile(dist, 98.5))
    r_min = float(np.percentile(dist, 0.5))
    span = max(0.25, r985 - r_min)

    # Nonlinear foreground-aware distance curve: stretches foreground cave/rocks/pool/waterfall
    # cleanly across the 0.0s..1.1s window while keeping sky/horizon filling across 1.1s..1.95s,
    # matching Vision Pro's visual pacing in the reference video.
    d_norm = np.clip((dist - r_min) / span, 0.0, 1.0)
    wave_pos = np.power(d_norm, 0.45)

    # A single resource lets the renderer depth-sort overlapping translucent splats together.
    model_path = f"gallery/{scene_id}/world.ply"
    write_ply(output_dir / "world.ply", vertices)
    grain = deterministic_hash(pos)
    seed_count = min(REVEAL_SEED_COUNT, len(pts))
    rng = np.random.default_rng(0)
    all_seed_idx = rng.choice(len(pts), size=seed_count, replace=False)

    seed_file = output_dir / "reveal_seeds.bin"
    with seed_file.open("wb") as out:
        out.write(struct.pack("<I", int(all_seed_idx.shape[0])))
        for idx in all_seed_idx:
            v = pts[idx]
            x, y, z = float(v[0]), float(v[1]), float(v[2])
            r = int(round(max(0.0, min(1.0, float(v[6]) * DC_BASIS + 0.5)) * 255.0))
            g = int(round(max(0.0, min(1.0, float(v[7]) * DC_BASIS + 0.5)) * 255.0))
            b = int(round(max(0.0, min(1.0, float(v[8]) * DC_BASIS + 0.5)) * 255.0))
            rgba = r | (g << 8) | (b << 16) | (255 << 24)
            g_val = float(grain[idx])
            arr_val = float(np.clip(wave_pos[idx] * REVEAL_ARRIVAL_SPAN + 0.034 * g_val, 0.0, REVEAL_ARRIVAL_SPAN + 0.04))
            out.write(SEED_RECORD.pack(x, y, z, arr_val, g_val, rgba))

    return [{"path": model_path, "arrival": 0.14}], f"gallery/{scene_id}/reveal_seeds.bin"


def prepare(source: Path, target: Path) -> None:
    repo = source.parents[2]
    gallery = target / "gallery"
    if gallery.exists():
        shutil.rmtree(gallery)
    gallery.mkdir(parents=True, exist_ok=True)
    scenes = json.loads((source / "Scenes.json").read_text(encoding="utf-8"))
    for scene in scenes:
        original_photo = Path(scene["photo"])
        built_in = Path(f"{scene['id']}{original_photo.suffix.lower()}")
        scene["phone"] = (
            built_in if (repo / "Phone" / built_in).is_file()
            else Path(f"scene-{scene['id']}") / original_photo.name
        ).as_posix()
        output = gallery / scene["id"]
        output.mkdir(exist_ok=True)

        # Copy paired photo pixel-identically.
        photo_asset = source / scene["photo"]
        photo_name = f"photo{photo_asset.suffix.lower()}"
        shutil.copyfile(photo_asset, output / photo_name)
        scene["photo"] = f"gallery/{scene['id']}/{photo_name}"

        # Merge the model and prop before sorting translucent Gaussians.
        model_asset = source / scene["model"]
        clouds = [load_gaussian_asset(model_asset)]
        if "prop" in scene and scene["prop"]:
            prop_asset = source / scene["prop"]
            clouds.append(load_gaussian_asset(prop_asset))
        merged = np.concatenate(clouds, axis=0) if len(clouds) > 1 else clouds[0]
        shells, seeds_rel = build_reveal_assets(merged, output, scene["id"])

        scene["shells"] = shells
        scene["revealSeeds"] = seeds_rel
        # The merged resource contains both model and prop.
        scene["model"] = shells[0]["path"]
        scene.pop("prop", None)

    (gallery / "scenes.json").write_text(json.dumps(scenes, ensure_ascii=False, indent=2), encoding="utf-8")
    for notice in ("LICENSE", "NOTICE"):
        shutil.copyfile(repo / notice, target / notice)


if __name__ == "__main__":
    prepare(*(Path(path) for path in sys.argv[1:]))

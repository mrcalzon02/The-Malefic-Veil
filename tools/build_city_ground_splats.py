"""Paint original metric, transparent road decals and export staged GLBs.

Run with Blender 5, --background --python-exit-code 1 --python this_file.
The raster brush and recipes are editable source. No asset photographs or
licensed image fragments are needed to reproduce any decal.
"""
import hashlib
import json
import math
from pathlib import Path
import struct
import sys
import zlib

import bpy
from mathutils import Vector
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
from inspect_structure_quality import inspect
from structure_art import reset


ROOT = Path(__file__).resolve().parents[1]
STAGING = ROOT / "build/candidates/city-ground-splats"
PREVIEWS = ROOT / "previews/city-sections/ground-splats"
SIZE = 512
LIFT = .012
RECIPES = {
    "dirt": (2.30, 1.45, .91, 184, "Fine blown mud and dust", ("curb", "asphalt", "paving")),
    "gravel": (2.40, 1.32, .79, 307, "Loose shoulder gravel", ("roadside", "lane-edge", "asphalt")),
    "rubble": (1.50, 1.18, .84, 552, "Broken asphalt, brick and mortar", ("service-yard", "paving")),
    "trash": (1.83, 1.03, .67, 109, "Receipts, wrappers and street paper", ("curb", "alley", "paving")),
    "leaves": (2.05, 1.00, .84, 881, "Dead leaves swept into a drift", ("curb", "planting-edge", "paving")),
    "oil-tire": (2.35, 1.24, .37, 676, "Leaked oil with tire rub", ("parking", "service-yard", "asphalt")),
}


def relative(path):
    return path.relative_to(ROOT).as_posix()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")


def write_png(path, pixels):
    """Store precisely the authored, straight-alpha sRGB bytes."""
    h, w = pixels.shape[:2]

    def chunk(name, payload):
        return (struct.pack(">I", len(payload)) + name + payload
                + struct.pack(">I", zlib.crc32(name + payload)))

    scanlines = b"".join(b"\0" + row.tobytes() for row in pixels)
    data = (
        b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">2I5B", w, h, 8, 6, 0, 0, 0))
        + chunk(b"sRGB", b"\x00") + chunk(b"IDAT", zlib.compress(scanlines, 7)) + chunk(b"IEND", b"")
    )
    path.write_bytes(data)


class Painter:
    def __init__(self, seed):
        self.random = np.random.default_rng(seed)
        self.x, self.y = np.meshgrid(np.arange(SIZE), np.arange(SIZE))
        self.u = (self.x + .5) * 2 / SIZE - 1
        self.v = (self.y + .5) * 2 / SIZE - 1
        self.premult = np.zeros((SIZE, SIZE, 3), dtype=np.float32)
        self.alpha = np.zeros((SIZE, SIZE), dtype=np.float32)

    def noise(self, cells):
        coarse = self.random.random((cells, cells))
        t = np.linspace(0, cells - 1.001, SIZE)
        i = t.astype("int32")
        f = t - i
        f = f * f * (3 - 2 * f)
        a = coarse[i[:, None], i[None, :]] * (1 - f) + coarse[i[:, None], i[None, :] + 1] * f
        b = coarse[i[:, None] + 1, i[None, :]] * (1 - f) + coarse[i[:, None] + 1, i[None, :] + 1] * f
        return (a * (1 - f[:, None]) + b * f[:, None]).astype("float32")

    def layer(self, color, alpha, sl=(slice(None), slice(None))):
        alpha = np.asarray(alpha, dtype=np.float32).clip(0, 1)
        color = np.asarray(color, dtype=np.float32)
        old = self.premult[sl]
        self.premult[sl] = color * alpha[..., None] + old * (1 - alpha[..., None])
        self.alpha[sl] = alpha + self.alpha[sl] * (1 - alpha)

    def spread(self, center, radii, yaw, turbulence, edge):
        u, v = self.u - center[0], self.v - center[1]
        c, s = math.cos(yaw), math.sin(yaw)
        distance = np.hypot((u * c + v * s) / radii[0], (-u * s + v * c) / radii[1])
        return ((1 - distance + turbulence) / edge).clip(0, 1)

    def polygon(self, points, color, opacity=1.0, tone=0.0):
        points = np.asarray(points, dtype=np.float32)
        lower = np.maximum(np.floor(points.min(axis=0)).astype(int) - 2, 0)
        upper = np.minimum(np.ceil(points.max(axis=0)).astype(int) + 3, SIZE)
        if np.any(lower >= upper):
            return
        sl = slice(lower[1], upper[1]), slice(lower[0], upper[0])
        xx, yy = self.x[sl], self.y[sl]
        coverage = np.zeros(xx.shape, np.float32)
        # Even-odd mask works with clipped/chipped silhouette polygons too.
        for dx, dy in ((.24, .24), (.74, .24), (.24, .74), (.74, .74)):
            x, y = xx + dx, yy + dy
            inside = np.zeros(xx.shape, dtype=bool)
            for (x1, y1), (x2, y2) in zip(points, np.roll(points, -1, axis=0)):
                if y1 != y2:
                    inside ^= ((y1 > y) != (y2 > y)) & (x < (x2 - x1) * (y - y1) / (y2 - y1) + x1)
            coverage += inside * .25
        base = np.asarray(color, dtype=np.float32)
        if tone:
            variation = self.random.uniform(-tone, tone, size=xx.shape) + (points[:, 1].mean() - yy) * .14
            base = (base + variation[..., None]).clip(0, 255)
        self.layer(base, coverage * opacity, sl)

    def position(self, center=(0., 0.), spread=(.32, .22), angle=0.0, tail=0.0):
        c, s = math.cos(angle), math.sin(angle)
        for _ in range(64):
            px, py = self.random.normal(0, spread)
            px += tail * py * abs(py)
            u, v = center[0] + c * px - s * py, center[1] + s * px + c * py
            # Outliers still end well before the alpha-safe perimeter.
            if max(abs(u), abs(v)) < .72:
                return np.array(((u + 1) * SIZE / 2, (v + 1) * SIZE / 2))
        raise ValueError("Unusable paint particle distribution")

    def chip(self, at, radius, color, squash=1., opacity=1., sides=5, detail=True):
        a = np.arange(sides) * math.tau / sides + self.random.uniform(0, math.tau)
        r = self.random.uniform(.68, 1.18, size=sides) * radius
        points = at + np.column_stack((np.cos(a) * r, np.sin(a) * r * squash))
        if radius > 2.2:
            self.polygon(points + (max(.75, radius * .12), max(1.0, radius * .17)), (22, 21, 20), opacity * .31)
        self.polygon(points, color, opacity, tone=5 if detail else 0)
        if detail and radius > 3.9:
            top = int(np.argmin(points[:, 1]))
            light = np.asarray(color) * 1.24 + 6
            dark = np.asarray(color) * .66
            near = (at * .60 + points[top] * .40)
            self.polygon([points[top], points[top - 1], near, points[(top + 1) % sides]], light.clip(0, 255), opacity * .84, 2)
            bottom = int(np.argmax(points[:, 1]))
            self.polygon([points[bottom], points[bottom - 1], at, points[(bottom + 1) % sides]], dark, opacity * .69, 4)

    def output(self):
        # The PNG uses straight alpha. Paint edge RGB under zero alpha to avoid
        # black fringes when a renderer generates mipmaps.
        color = np.broadcast_to(np.array((90., 80., 67.), np.float32), self.premult.shape).copy()
        alpha = self.alpha
        np.divide(self.premult, alpha[..., None], out=color, where=alpha[..., None] > 1e-6)
        span = np.maximum(abs(self.u), abs(self.v))
        alpha = alpha * ((.975 - span) / .05).clip(0, 1)
        return np.dstack((color, alpha * 255)).clip(0, 255).round().astype("uint8")


def grit_bed(p, center, radii, yaw, alpha, tint, strength=1.):
    broad, clumps, coarse = p.noise(12), p.noise(29), p.noise(75)
    grain = p.random.random((SIZE, SIZE))
    roughness = (broad - .5) * .31 + (clumps - .5) * .16 + (coarse - .5) * .07
    mask = p.spread(center, radii, yaw, roughness, .46)
    scatter = (.46 + clumps * .37 + coarse * .24 + grain * .12).clip(0, 1)
    variation = (broad - .51) * 33 + (clumps - .5) * 14 + (coarse - .55) * 26 + (grain - .5) * 23
    rgb = (np.asarray(tint)[None, None, :] + variation[..., None] * strength).clip(0, 255)
    p.layer(rgb, mask * scatter * alpha)


def dirt(p):
    grit_bed(p, (-.13, -.10), (.82, .57), -.15, .78, (121, 103, 75))
    grit_bed(p, (.21, .22), (.51, .31), -.48, .50, (94, 79, 61))
    grit_bed(p, (-.52, .33), (.24, .19), .11, .58, (137, 116, 82))
    for _ in range(124):
        at = p.position(spread=(.42, .29), angle=-.12)
        size = p.random.uniform(.9, 4.0)
        color = (p.random.uniform(100, 156), p.random.uniform(86, 117), p.random.uniform(58, 91))
        p.chip(at, size, color, squash=.65, opacity=p.random.uniform(.18, .51), detail=False)


def gravel(p):
    grit_bed(p, (.04, -.03), (.84, .31), -.13, .41, (88, 80, 67))
    for index in range(312):
        at = p.position(spread=(.41, .14), angle=-.22, tail=1.8)
        if index % 5 == 0:
            at = p.position((.32, -.18), (.19, .25), angle=.31)
        tone = p.random.uniform(77, 148)
        tint = p.random.choice((-.13, -.02, .11))
        p.chip(at, p.random.uniform(1.75, 6.6) * p.random.uniform(.64, 1.2),
               (tone * (1 + tint), tone * .96, tone * (.88 - tint)), squash=p.random.uniform(.64, 1.0),
               opacity=p.random.uniform(.62, .97), sides=int(p.random.integers(4, 8)))


def rubble(p):
    grit_bed(p, (-.06, -.09), (.68, .49), .22, .47, (103, 96, 84))
    for i in range(71):
        at = p.position(spread=(.29, .24), angle=.28, tail=-.66)
        colors = ((133, 127, 115), (166, 156, 134), (91, 86, 80), (120, 75, 55), (76, 78, 75))
        color = colors[int(p.random.integers(len(colors)))]
        radius = p.random.uniform(2.7, 8.5) if i < 48 else p.random.uniform(8, 20)
        p.chip(at, radius, color, squash=p.random.uniform(.54, .9), opacity=p.random.uniform(.76, .98), sides=int(p.random.integers(3, 7)))
    for at, scale, col in [
        ((173, 209), 25, (143, 118, 98)), ((334, 297), 25.5, (113, 69, 51)),
        ((267, 183), 19, (124, 116, 100)), ((281, 334), 18.6, (163, 153, 132)),
    ]:
        p.chip(np.array(at), scale, col, squash=.8, opacity=1., sides=5)


def transform(points, x, y, scale, yaw):
    c, s = math.cos(yaw), math.sin(yaw)
    return [(x + (u * c - v * s) * scale, y + (u * s + v * c) * scale) for u, v in points]


def paper(p, at, scale, yaw, color, form, ink):
    shapes = [
        [(-1.0, -.67), (.16, -.71), (.79, -.49), (1, .19), (.69, .72), (-.66, .68), (-.90, .30)],
        [(-1.0, -.37), (-.71, -.68), (.93, -.52), (1, .22), (.57, .57), (-.81, .43)],
        [(-1.0, -.55), (.60, -.62), (1, -.32), (.76, .64), (.28, .57), (-.59, .71), (-.94, .29)],
    ]
    points = transform(shapes[form], *at, scale, yaw)
    p.polygon([(u + scale * .12, v + scale * .15) for u, v in points], (15, 16, 16), .51)
    p.polygon(points, color, .97, 8)
    p.polygon(transform([(.2, -.64), (.8, -.48), (1, -.18), (.45, -.24)], *at, scale, yaw),
              (np.asarray(color) + 32).clip(0, 235), .66, 4)
    p.polygon(transform([(-.76, -.29), (-.25, -.62), (.52, .51), (.30, .57)], *at, scale, yaw),
              np.asarray(color) * .66, .32, 7)
    if ink:
        ink_color = (64, 63, 59) if form != 1 else (89, 67, 61)
        for k, length in enumerate((.94, 1.16, 1., .81, .98)):
            y = -.34 + k * .11
            p.polygon(transform([(-.60, y), (-.60 + length, y), (-.60 + length, y + .038), (-.60, y + .038)], *at, scale, yaw),
                      ink_color, .83 if k == 0 else .52, 2)


def trash(p):
    grit_bed(p, (-.09, .08), (.77, .40), -.21, .34, (96, 86, 69))
    for i in range(32):
        at = p.position(spread=(.41, .18), angle=-.25)
        color = ((140, 133, 112), (183, 175, 154), (111, 97, 79), (89, 108, 103))[i % 4]
        paper(p, at, p.random.uniform(3.4, 9.3), p.random.uniform(-math.pi, math.pi), color, i % 3, False)
    major = [
        ((172, 278), 23, -.52, (181, 176, 155), 0, True),
        ((258, 212), 25, .20, (169, 164, 145), 2, True),
        ((312, 265), 18, -.32, (119, 70, 57), 1, False),
        ((361, 182), 17, .71, (160, 149, 120), 0, True),
        ((217, 330), 16, -.22, (80, 111, 102), 1, False),
        ((109, 238), 12, .18, (172, 161, 139), 2, False),
        ((399, 290), 14, -.89, (119, 90, 62), 2, False),
    ]
    for spec in major:
        paper(p, *spec)
    for at, radius, col in [((326, 206), 9, (102, 103, 94)), ((137, 310), 8, (118, 104, 83)), ((265, 330), 7, (83, 87, 79))]:
        p.chip(np.array(at), radius, col, squash=.47, opacity=.96, sides=6)


def leaves(p):
    grit_bed(p, (0, -.07), (.81, .41), -.20, .33, (113, 93, 61))
    colors = ((139, 89, 42), (129, 83, 45), (150, 116, 66), (97, 76, 51), (109, 66, 44), (117, 111, 63))
    shape = [(-1, 0), (-.49, -.35), (-.20, -.28), (.13, -.37), (.42, -.27), (1, .05),
             (.48, .20), (.15, .29), (-.19, .26), (-.35, .34)]
    for i in range(90):
        loc = p.position(spread=(.42, .18), angle=-.28)
        sz = p.random.uniform(2.5, 9.5) * (1.40 if i % 13 == 0 else 1)
        yaw = p.random.uniform(0, math.tau)
        col = np.asarray(colors[i % len(colors)])
        pts = transform(shape, *loc, sz, yaw)
        p.polygon([(u + 1, v + 1.5) for u, v in pts], (32, 24, 16), .35)
        p.polygon(pts, col, p.random.uniform(.70, .99), 8)
        if sz > 4.3:
            vein = [(-.91, -.019), (.72, .018), (.69, .069), (-.82, .047)]
            p.polygon(transform(vein, *loc, sz, yaw), col * 1.26 + 3, .65)


def oil_tire(p):
    broad, finer, grain = p.noise(13), p.noise(53), p.random.random((SIZE, SIZE))
    edge = (broad - .5) * .34 + (finer - .5) * .11
    main = p.spread((-.11, -.01), (.66, .42), -.25, edge, .4)
    v = (broad - .45) * 28 + (finer - .56) * 11 + (grain - .5) * 8
    rgb = (np.asarray((39, 32, 26))[None, None, :] + v[..., None]).clip(0, 255)
    p.layer(rgb, main * .62)
    core = p.spread((-.17, .05), (.49, .31), -.36, edge * .53, .45)
    p.layer((36, 33, 29), core * .34)
    for center, radii, opacity in [((.22, -.18), (.42, .083), .36), ((.07, .36), (.53, .08), .4)]:
        mark = p.spread(center, radii, -.29, edge * .42, .38)
        p.layer((35, 36, 33), mark * opacity * (.55 + .43 * finer))
    for _ in range(15):
        p.chip(p.position(spread=(.33, .24), angle=-.31), p.random.uniform(1.25, 3.5),
               (46, 39, 28), squash=.68, opacity=p.random.uniform(.40, .56), detail=False)


PAINT = {"dirt": dirt, "gravel": gravel, "rubble": rubble, "trash": trash, "leaves": leaves, "oil-tire": oil_tire}


def import_card(path):
    known = set(bpy.context.scene.objects)
    bpy.ops.import_scene.gltf(filepath=str(path))
    return next(obj for obj in bpy.context.scene.objects if obj not in known and obj.type == "MESH")


def create_card(key, recipe):
    width, length, roughness, seed, label, placement = recipe
    ident = "ground-splat-" + key
    stage = STAGING / ident
    stage.mkdir(parents=True, exist_ok=True)
    art = stage / (ident + "-albedo.png")
    painter = Painter(seed)
    PAINT[key](painter)
    write_png(art, painter.output())
    reset()
    image = bpy.data.images.load(str(art))
    image.pack()
    mat = bpy.data.materials.new(label)
    mat.use_nodes = True
    mat.surface_render_method = "BLENDED"
    mat.use_backface_culling = True
    mat.use_transparency_overlap = False
    nodes = mat.node_tree.nodes
    lit = nodes.get("Principled BSDF")
    lit.inputs["Roughness"].default_value = roughness
    lit.inputs["Specular IOR Level"].default_value = .32 if key == "oil-tire" else .19
    color = nodes.new("ShaderNodeTexImage")
    color.image = image
    color.interpolation = "Linear"
    color.extension = "CLIP"
    mat.node_tree.links.new(color.outputs["Color"], lit.inputs["Base Color"])
    mat.node_tree.links.new(color.outputs["Alpha"], lit.inputs["Alpha"])
    mesh = bpy.data.meshes.new(ident)
    mesh.from_pydata(
        [(-width / 2, -length / 2, LIFT), (width / 2, -length / 2, LIFT),
         (width / 2, length / 2, LIFT), (-width / 2, length / 2, LIFT)],
        [],
        [(0, 1, 2), (0, 2, 3)],
    )
    uvs = mesh.uv_layers.new(name=" decal UV")
    coords = [(0, 0), (1, 0), (1, 1), (0, 1)]
    for loop in mesh.loops:
        uvs.uv[loop.index].vector = coords[loop.vertex_index]
    obj = bpy.data.objects.new(ident, mesh)
    bpy.context.collection.objects.link(obj)
    obj.data.materials.append(mat)
    obj["ground_splat"] = True
    obj["art_footprint_m"] = [width, length]
    obj["ground_offset_m"] = LIFT
    obj["collision"] = False
    obj["authoring_category"] = key
    obj.select_set(True)
    bpy.context.view_layer.objects.active = obj
    glb = stage / (ident + ".glb")
    master = stage / (ident + "-source.blend")
    bpy.context.preferences.filepaths.save_version = 0
    bpy.ops.wm.save_as_mainfile(filepath=str(master))
    bpy.ops.export_scene.gltf(filepath=str(glb), export_format="GLB", export_extras=True,
                              export_animations=False, use_selection=True)
    record = dict(
        id=ident, label=label, category="city-ground-overlay", path=relative(glb), texture=relative(art),
        source=relative(master), dimensions_m=[width, length], ground_offset_m=LIFT, collision=False,
        surface_filters=list(placement), alpha_mode="BLEND", roughness=roughness,
        asset_sha256=digest(glb), texture_sha256=digest(art),
        build_scope="editor staging", placement_kind="surface-decal", plot_id="plot-5",
        local_bounds_z_up=[[-width / 2, -length / 2, LIFT], [width / 2, length / 2, LIFT]],
        searchable=False, interaction="visual only", gatherable=False, drops=[],
    )
    write_json(stage / "authored-contract.json", record)
    print(f"GROUND_SPLAT_EXPORTED {ident}", flush=True)
    return record


def review_scene(resolution):
    scene = bpy.context.scene
    scene.render.engine = "CYCLES"
    scene.cycles.samples = 8
    scene.cycles.use_denoising = True
    scene.render.resolution_x, scene.render.resolution_y = resolution
    scene.render.resolution_percentage = 100
    scene.world = bpy.data.worlds.new("Street overcast")
    scene.world.use_nodes = True
    sky = scene.world.node_tree.nodes["Background"]
    sky.inputs["Color"].default_value = (.37, .44, .54, 1)
    sky.inputs["Strength"].default_value = .42
    scene.view_settings.view_transform = "AgX"
    bpy.ops.object.light_add(type="AREA", location=(-2., -4., 5.5))
    light = bpy.context.object
    light.data.energy = 500
    light.data.shape = "DISK"
    light.data.size = 6.
    light.rotation_euler = (Vector((0., 0., 0.)) - light.location).to_track_quat("-Z", "Y").to_euler()
    bpy.ops.object.camera_add()
    camera = bpy.context.object
    camera.data.type = "ORTHO"
    scene.camera = camera
    return scene, camera


def pavement(name, size, location, base, variance):
    bpy.ops.mesh.primitive_plane_add(size=size, location=location)
    obj = bpy.context.object
    obj.name = name
    mat = bpy.data.materials.new(name)
    mat.use_nodes = True
    nodes, links = mat.node_tree.nodes, mat.node_tree.links
    light = nodes.get("Principled BSDF")
    light.inputs["Roughness"].default_value = .91
    noise = nodes.new("ShaderNodeTexNoise")
    noise.inputs["Scale"].default_value = 61.
    noise.inputs["Detail"].default_value = 2.0
    world_position = nodes.new("ShaderNodeNewGeometry")
    links.new(world_position.outputs["Position"], noise.inputs["Vector"])
    tones = nodes.new("ShaderNodeValToRGB")
    for i, entry in enumerate(tones.color_ramp.elements):
        entry.color = (*[v * (1 + (2 * i - 1) * variance) for v in base], 1)
    links.new(noise.outputs["Fac"], tones.inputs["Fac"])
    links.new(tones.outputs[0], light.inputs["Base Color"])
    obj.data.materials.append(mat)
    return obj


def camera_shot(scene, camera, path, direction, target, scale):
    target = Vector(target)
    camera.location = target + Vector(direction)
    camera.rotation_euler = (target - camera.location).to_track_quat("-Z", "Y").to_euler()
    camera.data.ortho_scale = scale
    path.parent.mkdir(parents=True, exist_ok=True)
    scene.render.filepath = str(path)
    bpy.ops.render.render(write_still=True)


def render_card(record):
    reset()
    path = ROOT / record["path"]
    decal = import_card(path)
    width = record["dimensions_m"][0]
    key = record["id"].split("ground-splat-")[1]
    scene, camera = review_scene((640, 480))
    backdrop = (.107, .100, .086) if key in {"trash", "leaves"} else (.065, .069, .073)
    ground = pavement("Street material review", 200, (0, 0, 0), backdrop, .15)
    views = (
        ("front", (1.15, -2.35, 4.76), (0., 0., 0.), width * 1.25),
        ("rear", (-.95, 2.75, 3.34), (0., 0., 0.), width * 1.25),
        ("closeup", (.34, -.78, 4.0), (0., 0., 0.), width * .81),
        ("clay", (1.05, -2., 4.29), (0., 0., 0.), width * 1.25),
    )
    renders = {}
    for name, direction, target, span in views:
        if name == "clay":
            # Keep the authored alpha silhouette visible in clay, so this
            # render checks the actual mask rather than the deliberately hidden quad.
            mat = decal.data.materials[0]
            bsdf = next(n for n in mat.node_tree.nodes if n.type == "BSDF_PRINCIPLED")
            sockets = bsdf.inputs["Base Color"]
            for link in tuple(sockets.links):
                mat.node_tree.links.remove(link)
            sockets.default_value = (.24, .245, .251, 1)
            bsdf.inputs["Roughness"].default_value = .87
        image = PREVIEWS / record["id"] / (name + ".png")
        camera_shot(scene, camera, image, direction, target, span)
        renders[name] = dict(path=relative(image), sha256=digest(image))
    write_json(path.parent / "render-evidence.json", {"asset_sha256": digest(path), "renders": renders})
    return renders


def render_street(rows):
    reset()
    scene, camera = review_scene((1296, 792))
    pavement("Aged asphalt street", 200, (0, 0, 0), (.068, .072, .077), .22)
    walk = pavement("Concrete pavement bed", 1, (0, 1.50, .087), (.16, .146, .122), .25)
    walk.scale = (200, 1.8, 1)
    # Keep the asphalt/concrete edge legible without a stretched noise texture.
    # Slabs use world-space materials so their aggregate scale matches the curb.
    for slab_y in (1.046, 1.946):
        for slab_x in range(-8, 9):
            slab = pavement("Worn concrete slab", 1, (slab_x, slab_y, .094),
                            (.198 + ((slab_x * 5) % 7 - 3) * .005, .170, .138), .21)
            slab.scale = (.986, .886, 1)
    # Strip beneath the raised pavement catches the low curb shadow.
    bpy.ops.mesh.primitive_cube_add(size=1, location=(0, .64, .039))
    curb = bpy.context.object
    curb.name = "Stone curb"
    curb.dimensions = (12., .16, .10)
    curb.data.materials.append(walk.data.materials[0])
    # Network of actual, reimported GLBs on the asphalt and alongside the curb.
    placements = [
        (-2.84, -.33, 0., .13), (-.14, -1.58, 0., -.29), (1.77, -.56, 0., .28),
        (2.49, 1.13, .094, .23), (-1.79, 1.56, .094, -.34), (3.22, -1.69, 0., -.13),
    ]
    for record, (x, y, z, angle) in zip(rows, placements):
        obj = import_card(ROOT / record["path"])
        obj.location.x += x
        obj.location.y += y
        obj.location.z += z
        obj.rotation_euler.z += angle
    picture = PREVIEWS / "street-contact-sheet.png"
    camera_shot(scene, camera, picture, (1.03, -3.15, 8.90), (.17, -.02, .00), 8.90)
    return picture


def gltf_json(path):
    data = path.read_bytes()
    assert data[:4] == b"glTF", f"{path.name} is not glTF binary"
    size, kind = struct.unpack_from("<I4s", data, 12)
    assert kind == b"JSON", f"{path.name} misses its JSON chunk"
    return json.loads(data[20:20 + size])


def verify_card(record, inspected):
    gltf = gltf_json(ROOT / record["path"])
    assert len(gltf["meshes"]) == 1 and len(gltf["materials"]) == 1
    assert inspected["triangles"] == 2 and inspected["uv_coverage"] == 1.0
    assert inspected["textured_fraction"] == 1.0 and len(inspected["meshes"]) == 1
    mat = gltf["materials"][0]
    assert mat["alphaMode"] == "BLEND" and not mat.get("doubleSided", False)
    image_record = gltf["images"][0]
    assert len(gltf["images"]) == 1 and image_record["mimeType"] == "image/png"
    assert "bufferView" in image_record and "uri" not in image_record
    assert all(abs(a - b) < 1e-6 for t, expected in zip(inspected["meshes"][0]["bounds"], record["local_bounds_z_up"])
               for a, b in zip(t, expected))
    image = next(img for img in bpy.data.images if img.packed_file and img.size[:] == (SIZE, SIZE))
    buffer = np.empty(SIZE * SIZE * 4, dtype=np.float32)
    image.pixels.foreach_get(buffer)
    alpha = buffer.reshape((SIZE, SIZE, 4))[:, :, 3]
    perimeter = np.concatenate((alpha[:7, :].flatten(), alpha[-7:, :].flatten(),
                                alpha[:, :7].flatten(), alpha[:, -7:].flatten()))
    covered = float(np.count_nonzero(alpha > .12) / alpha.size)
    assert perimeter.max() < .005 and .012 < covered < .73 and alpha.max() > .4
    return dict(alpha_nontrivial_pixel_fraction=round(covered, 4), alpha_peak=round(float(alpha.max()), 4),
                clear_border_px=7, plane_max_elevation_m=round(inspected["meshes"][0]["bounds"][1][2], 5),
                single_sided=True, embedded_rgba_px=[SIZE, SIZE], triangle_count=2)


def main():
    rows = [create_card(key, recipe) for key, recipe in RECIPES.items()]
    paths = ROOT / "reports"
    reference_path = paths / "city-associated-inspection.json"
    if reference_path.is_file():
        refs = [row for row in json.loads(reference_path.read_text(encoding="utf-8"))
                if row["category"].startswith("reference-")]
    else:
        policy = json.loads((ROOT / "data/structure-quality-policy.json").read_text(encoding="utf-8"))
        refs = [inspect(dict(policy_ref, path=str(ROOT / policy_ref["path"]))) for policy_ref in policy["reference_sources"]]
    inspections = list(refs)
    for row in rows:
        actual = inspect({"id": row["id"], "category": row["category"], "path": str(ROOT / row["path"])})
        inspections.append(actual)
        row["technical_measurement"] = verify_card(row, actual)
        row["renders"] = render_card(row)
        print(f"GROUND_SPLAT_INSPECTED {row['id']} {row['technical_measurement']}", flush=True)
    street = render_street(rows)
    write_json(paths / "city-ground-splats-inspection.json", inspections)
    write_json(ROOT / "data/city-ground-splat-contracts.json", {row["id"]: row for row in rows})
    write_json(ROOT / "data/city-ground-splats.json",
               dict(schema_version=1, overview=dict(path=relative(street), sha256=digest(street)),
                    mounting="horizontal visual overlay at nominal floor +0.012 m", assets=rows))


if __name__ == "__main__":
    if "--overview-only" in sys.argv:
        manifest = ROOT / "data/city-ground-splats.json"
        data = json.loads(manifest.read_text(encoding="utf-8"))
        picture = render_street(data["assets"])
        data["overview"] = dict(path=relative(picture), sha256=digest(picture))
        write_json(manifest, data)
    else:
        main()

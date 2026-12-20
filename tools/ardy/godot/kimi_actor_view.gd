extends "res://scripts/game/tracked_actor_view.gd"
## Optional local Kimi take for matching Harness Body packets. The server
## still owns the root. Other users and unmatched clips keep the usual view.

const KIMI_PATH := "res://kimi/"
static var clips: Array = []
static var packed: PackedScene
var avatar: Node3D
var player: AnimationPlayer
var frame_number := 0
var clip_index := -1


static func load_assets() -> bool:
	if packed != null:
		return true
	var manifest = JSON.parse_string(FileAccess.get_file_as_string(KIMI_PATH + "kimi.json"))
	if not manifest is Array or manifest.is_empty():
		return false
	var doc := GLTFDocument.new()
	var state := GLTFState.new()
	var status := doc.append_from_file(KIMI_PATH + "kimi.glb", state)
	if status != OK:
		return false
	var model := doc.generate_scene(state)
	if model == null:
		return false
	var scene := PackedScene.new()
	status = scene.pack(model)
	model.free()
	if status != OK:
		return false
	clips = manifest
	packed = scene
	return true


func _attach() -> bool:
	if avatar != null:
		return player != null
	if not load_assets():
		return false
	avatar = packed.instantiate() as Node3D
	avatar.visible = false
	add_child(avatar)
	player = avatar.find_child("AnimationPlayer", true, false) as AnimationPlayer
	if player == null or player.get_animation_list().is_empty():
		avatar.queue_free()
		avatar = null
		return false
	player.play(player.get_animation_list()[0])
	player.pause()
	return true


static func _meters(v: Array) -> Vector3:
	return Vector3(v[0], v[1], v[2]) * .001


func _match(actor: State) -> int:
	# The pose buffer interpolates behind last_seq. Search a short window
	# backwards for the three observed trackers, preferring newer samples.
	var best := .08 * .08
	var found := -1
	clip_index = -1
	for i in clips.size():
		var frames: Array = clips[i].frames
		if actor.last_seq > frames.size():
			continue
		for j in range(actor.last_seq - 1, maxi(-1, actor.last_seq - 10), -1):
			var t: Array = frames[j].trackers_mm
			var err := actor.head_position.distance_squared_to(_meters(t[0]))
			err += actor.left_position.distance_squared_to(_meters(t[1]))
			err += actor.right_position.distance_squared_to(_meters(t[2]))
			if err < best:
				best = err
				found = j
				clip_index = i
	return found


func update_tracking(actor: State) -> void:
	if avatar != null and avatar.visible:
		rig.visible = true
	super.update_tracking(actor)
	frame_number = 0
	if avatar != null:
		avatar.visible = false
	if not actor.online or not actor.vr or actor.tracker_count != 3 or actor.name != "Harness Body":
		return
	if actor.last_seq < 1 or not _attach():
		return
	var index := _match(actor)
	if index < 0:
		return
	var frame: Dictionary = clips[clip_index].frames[index]
	frame_number = int(clips[clip_index].start) + index
	# GLTF conversion points the face toward +Z. Remove baked world motion
	# before the parent applies VRlite's interpolated root and heading.
	var local_root := Transform3D(Basis(Vector3.UP, frame.yaw_rad), _meters(frame.root_mm))
	avatar.transform = local_root.affine_inverse() * Transform3D(Basis(Vector3.UP, PI), Vector3.ZERO)
	player.seek(float(frame_number - 1) / 30.0, true)
	avatar.visible = true
	rig.visible = false
	_label.position.y = 1.84

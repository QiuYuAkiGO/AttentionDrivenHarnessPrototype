extends SceneTree
## Replay validated near-tier self echoes through VRlite's decoder, state
## interpolation and the exact view class installed by prepare-client.ps1.
const View = preload("res://scripts/game/kimi_actor_view.gd")
const State = preload("res://scripts/state/m0a_actor_state.gd")
const Frame = preload("res://scripts/state/m0a_pose_frame.gd")


func _initialize() -> void:
	call_deferred("_run")


func _run() -> void:
	if not View.load_assets():
		push_error("Cannot open the Kimi test assets")
		quit(1)
		return
	var files := OS.get_cmdline_user_args()
	if files.size() != View.clips.size():
		push_error("Supply one .bin echo file per take")
		quit(1)
		return
	var count := 0
	for i in files.size():
		var result := _replay(i, files[i])
		if result < 0:
			push_error("Kimi playback failed for take %d" % (i+1))
			quit(1)
			return
		count += result
	print("KIMI_OK frames=%d takes=%d" % [count, files.size()])
	quit()


func _replay(index: int, path: String) -> int:
	var file := FileAccess.open(path, FileAccess.READ)
	if file == null or file.get_length() == 0 or file.get_length() % 62 != 0:
		return -1
	var actor := State.new()
	actor.name = "Harness Body"
	var view := View.new()
	root.add_child(view)
	view.configure(1, actor.name, true)
	var count := 0
	var skeleton: Skeleton3D
	var last := 0
	var max_drift := 0.0
	var wrist_min := [100.0, 100.0]
	var wrist_max := [-100.0, -100.0]
	while file.get_position() < file.get_length():
		var packet := Frame.new()
		if not packet.decode(file.get_buffer(62)) or packet.sequence <= last:
			return -1
		# A compact replay skips model deliberation between actions. Start a
		# fresh sample window there instead of applying live idle correction
		# from the previous clip to its successor's first controller sample.
		if last > 0 and packet.tick - actor.last_tick > State.HOLD_GAP_TICKS:
			actor = State.new()
			actor.name = "Harness Body"
		last = packet.sequence
		actor.accept_frame(packet, packet.tick)
		actor.sample_remote(packet.tick, 1.0/30.0)
		view.position = actor.render_root
		view.quaternion = actor.render_rotation
		view.update_tracking(actor)
		if view.frame_number != int(View.clips[index].start) + last - 1 or not view.avatar.visible:
			push_error("Unexpected body pose at %d, got %d" % [last, view.frame_number])
			return -1
		if skeleton == null:
			skeleton = view.avatar.find_children("*", "Skeleton3D", true, false).front() as Skeleton3D
			if skeleton == null or skeleton.get_bone_count() != 268:
				return -1
			print("KIMI skeleton=", skeleton.get_bone_count(), " animation=", view.player.current_animation_length)
		var hip := view.to_local(skeleton.to_global(skeleton.get_bone_global_pose(skeleton.find_bone("Hips")).origin))
		max_drift = maxf(max_drift, Vector2(hip.x, hip.z).length())
		for j in 2:
			var bone := skeleton.find_bone("Hand.L" if j == 0 else "Hand.R")
			if bone == -1:
				bone = skeleton.find_bone("Hand_L" if j == 0 else "Hand_R")
			if bone == -1:
				push_error("Wrist missing")
				return -1
			var hand := view.to_local(skeleton.to_global(skeleton.get_bone_global_pose(bone).origin))
			var tracker := actor.left_position if j == 0 else actor.right_position
			if absf(tracker.x) > .18 and hand.x * tracker.x < 0.0:
				push_error("Mirrored wrist at frame %d: %s" % [last, hand])
				return -1
			wrist_min[j] = minf(wrist_min[j], hand.y)
			wrist_max[j] = maxf(wrist_max[j], hand.y)
		count += 1
	print("KIMI take=", index+1, " records=", count, " root_offset_m=", max_drift, " wrist_min_m=", wrist_min, " wrist_max_m=", wrist_max)
	actor.name = "other"
	view.update_tracking(actor)
	if not view.rig.visible or view.avatar.visible:
		return -1
	actor.name = "Harness Body"
	actor.head_position.y += 1.
	view.update_tracking(actor)
	if not view.rig.visible or view.avatar.visible:
		return -1
	actor.head_position.y -= 1.
	view.update_tracking(actor)
	actor.tracker_count = 0
	view.update_tracking(actor)
	if view.avatar.visible or not view.original[0].visible:
		return -1
	view.free()
	# In the yard take the hips deliberately shift back 62 mm while crouching.
	var allowance := .085 if View.clips[index].get("gesture","") == "yard" else .055
	if last != View.clips[index].frames.size() or max_drift > allowance:
		return -1
	return count

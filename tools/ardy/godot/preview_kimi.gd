extends SceneTree
## Local inspector. Play only poses received from the loopback server.
const View = preload("res://scripts/game/kimi_actor_view.gd")
const State = preload("res://scripts/state/m0a_actor_state.gd")
const Frame = preload("res://scripts/state/m0a_pose_frame.gd")
const Yard = preload("res://scripts/tests/yard_view.gd")
const INK := Color("202a40")
const BLUE := Color("4453bd")

var view := View.new()
var camera := Camera3D.new()
var floor_material := ShaderMaterial.new()
var skeleton: Skeleton3D
var feet: Array[int] = []
var samples: Array = []
var takes: Array[int] = []
var starts: Array[int] = []
var font := SystemFont.new()
var rail := HSlider.new()
var time_label := Label.new()
var title := Label.new()
var toggle: Button
var speed_button: Button
var playhead := 0.0
var speed := 1.0
var angle := 0.0
var elevation := .1
var previous := -1
var playing := true
var dragging := false
var loaded := false
var yard: Yard


func _initialize() -> void:
	call_deferred("_start")


func _start() -> void:
	if not View.load_assets() or not _load_echoes():
		push_error("Missing Kimi assets or validated echo files")
		quit(1)
		return
	root.title = "VRlite   /   Kimi LC04"
	root.min_size = Vector2i(680, 580)
	root.msaa_3d = Viewport.MSAA_4X
	root.add_child(view)
	view.configure(1, "Harness Body", true)
	view._label.visible = false
	_stage()
	_toolbar()
	if FileAccess.file_exists("res://kimi/yard.json"):
		yard = Yard.new()
		if not yard.load_session(root, font, samples.size()):
			quit(1)
			return
		camera.size = 3.92
	root.window_input.connect(_input_event)
	_show_frame(0)
	var args := OS.get_cmdline_user_args()
	if args.size() == 2 and args[0] == "--snapshot":
		var snapshots := [23, samples.size()-1]
		if yard != null:
			snapshots = [0, samples.size()-1]
			for ch in yard.data.chapters:
				snapshots.append(int(ch.end)-1)
		for i in snapshots:
			_show_frame(mini(i, samples.size()-1))
			for step in 5:
				await RenderingServer.frame_post_draw
			root.get_texture().get_image().save_png(args[1].path_join("godot-%03d.png" % (i+1)))
		quit()
		return
	loaded = true


func _load_echoes() -> bool:
	for take in View.clips.size():
		var file := FileAccess.open("res://kimi/take-%d.bin" % take, FileAccess.READ)
		if file == null or file.get_length() == 0 or file.get_length() % 62 != 0:
			return false
		starts.append(samples.size())
		var base := Transform3D.IDENTITY
		while file.get_position() < file.get_length():
			var frame := Frame.new()
			if not frame.decode(file.get_buffer(62)):
				return false
			var actor := State.new()
			actor.name = "Harness Body"
			actor.accept_frame(frame, frame.tick)
			actor.sample_remote(frame.tick, 1.0/30.0)
			var pose := Transform3D(Basis(actor.render_rotation), actor.render_root)
			if samples.size() == starts.back():
				base = pose.affine_inverse()
			samples.append([actor, base * pose])
			takes.append(take)
	return not samples.is_empty()


func _stage() -> void:
	root.add_child(camera)
	camera.projection = Camera3D.PROJECTION_ORTHOGONAL
	camera.size = 2.12
	camera.near = .2
	camera.far = 32.
	var env := Environment.new()
	env.background_mode = Environment.BG_COLOR
	env.background_color = Color("dce4f2")
	env.ambient_light_source = Environment.AMBIENT_SOURCE_COLOR
	env.ambient_light_color = Color("e6ecff")
	env.ambient_light_energy = .60
	env.tonemap_mode = Environment.TONE_MAPPER_AGX
	env.tonemap_exposure = 1.42
	env.ssao_enabled = true
	env.ssao_radius = .13
	env.ssao_intensity = 1.6
	camera.environment = env
	var ground := MeshInstance3D.new()
	var plane := PlaneMesh.new()
	plane.size = Vector2(80,80)
	ground.mesh = plane
	var shader := Shader.new()
	shader.code = """
shader_type spatial;
uniform vec3 left_foot;
uniform vec3 right_foot;
varying vec2 pos;
void vertex() { pos = (MODEL_MATRIX * vec4(VERTEX, 1.0)).xz; }
float contact(vec3 foot) {
	vec2 d = (pos - foot.xz) / vec2(.084, .136);
	return exp(-dot(d,d)) * exp(-max(0.,foot.y) * 38.);
}
void fragment() {
	float r = length(pos - vec2(0.,-.4));
	vec2 grid = abs(fract(pos * 2. + .5) - .5) / max(fwidth(pos * 2.), vec2(.0001));
	float line = 1. - min(1., min(grid.x, grid.y));
	float falloff = exp(-r*r*.26);
	float occlusion = min(1., contact(left_foot) + contact(right_foot));
	ALBEDO = mix(vec3(.25,.30,.41),vec3(.62,.68,.78),falloff)
		* (1. - .13 * line * falloff - .62 * occlusion);
	ROUGHNESS = 1.;
	SPECULAR = 0.;
}"""
	floor_material.shader = shader
	ground.material_override = floor_material
	root.add_child(ground)
	for i in 2:
		var light := DirectionalLight3D.new()
		light.rotation_degrees = Vector3(-50,-153,0) if i == 0 else Vector3(-35,25,0)
		light.light_energy = .55 if i == 0 else .25
		light.shadow_enabled = i == 0
		light.shadow_blur = 3.0
		light.directional_shadow_max_distance = 10.0
		root.add_child(light)


func _style(bg: Color) -> StyleBoxFlat:
	var style := StyleBoxFlat.new()
	style.bg_color = bg
	style.set_corner_radius_all(10)
	style.content_margin_left = 14
	style.content_margin_right = 14
	style.content_margin_top = 10
	style.content_margin_bottom = 10
	return style


func _button(text: String, cb: Callable, parent: Control) -> Button:
	var btn := Button.new()
	btn.text = text
	btn.focus_mode = Control.FOCUS_NONE
	btn.add_theme_font_override("font", font)
	btn.add_theme_font_size_override("font_size", 15)
	btn.add_theme_stylebox_override("normal", _style(Color("eff2fc")))
	btn.add_theme_stylebox_override("hover", _style(Color("dee4ff")))
	btn.add_theme_stylebox_override("pressed", _style(Color("cbd3ff")))
	for key in ["font_color", "font_hover_color", "font_pressed_color"]:
		btn.add_theme_color_override(key, BLUE)
	btn.pressed.connect(cb)
	parent.add_child(btn)
	return btn


func _label(label: Label, text: String, size: int, color: Color, parent: Node) -> void:
	label.text = text
	label.add_theme_font_override("font", font)
	label.add_theme_font_size_override("font_size", size)
	label.add_theme_color_override("font_color", color)
	parent.add_child(label)


func _toolbar() -> void:
	font.font_names = PackedStringArray(["Segoe UI", "Microsoft YaHei UI", "Noto Sans CJK SC"])
	var heading := VBoxContainer.new()
	root.add_child(heading)
	heading.position = Vector2(28,21)
	var nameplate := "VRlite    /    Neon × Kimi" if FileAccess.file_exists("res://kimi/yard.json") else "VRlite    /    Kimi LC04"
	_label(Label.new(), nameplate, 23, INK, heading)
	_label(title, "", 16, BLUE, heading)
	var hint := Label.new()
	_label(hint, "拖动旋转   ·   滚轮缩放", 14, INK, root)
	hint.set_anchors_preset(Control.PRESET_TOP_RIGHT)
	hint.offset_left = -189
	hint.offset_top = 29
	var bar := PanelContainer.new()
	root.add_child(bar)
	bar.set_anchors_preset(Control.PRESET_BOTTOM_WIDE)
	bar.offset_left = 24
	bar.offset_right = -24
	bar.offset_top = -85
	bar.offset_bottom = -20
	bar.add_theme_stylebox_override("panel", _style(Color("ffffffef")))
	var row := HBoxContainer.new()
	row.add_theme_constant_override("separation", 10)
	bar.add_child(row)
	toggle = _button("暂停", _pause, row)
	_button("下一段", _next, row)
	rail.max_value = samples.size()-1
	rail.size_flags_horizontal = Control.SIZE_EXPAND_FILL
	rail.size_flags_vertical = Control.SIZE_SHRINK_CENTER
	var track := _style(Color("d7dded"))
	track.set_content_margin_all(3.)
	var fill := _style(BLUE)
	fill.set_content_margin_all(3.)
	rail.add_theme_stylebox_override("slider", track)
	rail.add_theme_stylebox_override("grabber_area", fill)
	rail.add_theme_stylebox_override("grabber_area_highlight", fill)
	rail.focus_mode = Control.FOCUS_NONE
	rail.value_changed.connect(_scrub)
	row.add_child(rail)
	_label(time_label, "", 15, INK, row)
	speed_button = _button("1×", _speed, row)
	_button("复位", _reset, row)


func _pause() -> void:
	playing = not playing
	toggle.text = "暂停" if playing else "播放"


func _next() -> void:
	playhead = yard.next(int(playhead)) if yard != null else starts[(takes[int(playhead)]+1)%starts.size()]
	_show_frame(int(playhead))


func _scrub(t: float) -> void:
	playhead = t
	if playing:
		_pause()
	_show_frame(int(t))


func _speed() -> void:
	speed = .5 if speed == 1. else (.25 if speed == .5 else 1.)
	speed_button.text = str(speed).trim_suffix(".0") + "×"


func _reset() -> void:
	angle = 0.
	elevation = .1
	camera.size = 3.92 if yard != null else 2.12
	_position_camera(takes[int(playhead)])


func _position_camera(take: int) -> void:
	if yard != null:
		yard.position_camera(camera, previous, angle, elevation)
		return
	var end: Array = View.clips[take].frames.back().root_mm
	var distance := Vector3(end[0], end[1], end[2])*.001
	var center := distance*.5 + Vector3.UP*.78
	var yaw := angle - (.64 if distance.length() > .1 else .04)
	camera.position = center + Vector3(0, elevation*4, -4).rotated(Vector3.UP, yaw)
	camera.look_at(center)


func _show_frame(index: int) -> void:
	var actor: State = samples[index][0]
	view.transform = samples[index][1]
	view.update_tracking(actor)
	if view.frame_number > 0:
		if skeleton == null:
			skeleton = view.avatar.find_children("*", "Skeleton3D", true, false).front() as Skeleton3D
			for side in ["L", "R"]:
				var id := skeleton.find_bone("Foot." + side)
				feet.append(id if id >= 0 else skeleton.find_bone("Foot_" + side))
		for j in 2:
			var ankle := skeleton.global_transform * skeleton.get_bone_global_pose(feet[j])
			var p := ankle.origin + view.basis * Vector3(0., -.127, -.032)
			floor_material.set_shader_parameter("left_foot" if j == 0 else "right_foot", p)
	var take := takes[index]
	var names := {"right_wave":"右手挥手", "left_wave":"左手挥手", "left_point":"左手指向", "right_point":"右手指向"}
	title.text = "ARDY    /    %02d    %s" % [take+1, names.get(View.clips[take].get("gesture",""), "身体动作")]
	previous = index
	if yard != null:
		yard.show_sample(index, title)
	_position_camera(take)
	rail.set_value_no_signal(index)
	time_label.text = "%03d / %03d" % [index+1, samples.size()]


func _process(delta: float) -> bool:
	if loaded and playing:
		playhead = fmod(playhead + delta*30.*speed, samples.size())
		if int(playhead) != previous:
			_show_frame(int(playhead))
	return false


func _input_event(event: InputEvent) -> void:
	if not loaded:
		return
	if event is InputEventKey and event.pressed:
		match event.keycode:
			KEY_SPACE: _pause()
			KEY_RIGHT: _scrub(minf(samples.size()-1, floor(playhead)+1))
			KEY_LEFT: _scrub(maxf(0., floor(playhead)-1))
			KEY_HOME: _reset()
			KEY_ESCAPE: quit()
	if event is InputEventMouseButton:
		if event.button_index == MOUSE_BUTTON_LEFT:
			dragging = event.pressed and event.position.y < root.size.y - 85
		if event.pressed and event.button_index in [MOUSE_BUTTON_WHEEL_UP, MOUSE_BUTTON_WHEEL_DOWN]:
			camera.size = clampf(camera.size * (.92 if event.button_index == MOUSE_BUTTON_WHEEL_UP else 1./.92), .95, 4.)
	if dragging and event is InputEventMouseMotion:
		angle += event.relative.x * .009
		elevation = clampf(elevation + event.relative.y * .005, 0., .9)
		_position_camera(takes[int(playhead)])

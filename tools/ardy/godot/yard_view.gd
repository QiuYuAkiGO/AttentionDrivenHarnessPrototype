extends Node3D
## Reconstruct props in the same stage coordinates as the recorded Actor.
const PAINT := {"box-1": Color("27b7a9"), "box-2": Color("ffab4d"), "box-3": Color("506dd9")}
var data: Dictionary
var boxes: Dictionary = {}
var description := Label.new()


func load_session(parent: Window, font: Font, count: int) -> bool:
	data = JSON.parse_string(FileAccess.get_file_as_string("res://kimi/yard.json"))
	if data.props.size() != count or data.chapters.is_empty():
		return false
	parent.add_child(self)
	for key in data.props[0]:
		var part := MeshInstance3D.new()
		var mesh := BoxMesh.new()
		mesh.size = Vector3.ONE * .7
		var paint := StandardMaterial3D.new()
		paint.albedo_color = PAINT.get(key, Color("778096"))
		paint.roughness = .67
		mesh.material = paint
		part.mesh = mesh
		boxes[key] = part
		add_child(part)
		for i in 4:
			var marker := Label3D.new()
			marker.text = str(key).right(1).pad_zeros(2)
			marker.font_size = 80
			marker.outline_size = 0
			marker.pixel_size = .0028
			marker.rotation.y = i * PI/2.
			marker.position = marker.basis.z * .352
			part.add_child(marker)
	parent.add_child(description)
	description.add_theme_font_override("font", font)
	description.add_theme_font_size_override("font_size", 16)
	description.add_theme_color_override("font_color", Color("232d48"))
	description.position = Vector2(28,80)
	return true


func chapter(index: int) -> int:
	for i in data.chapters.size():
		if index < data.chapters[i].end:
			return i
	return data.chapters.size()-1


func next(index: int) -> int:
	return int(data.chapters[(chapter(index)+1)%data.chapters.size()].start)-1


func show_sample(index: int, title: Label) -> void:
	for key in boxes:
		var record: Array = data.props[index][key]
		var pos: Array = record[0]
		var obj: Node3D = boxes[key]
		obj.position = Vector3(pos[0],pos[1],pos[2])
		obj.rotation.y = record[1]
	var i := chapter(index)
	var event: Dictionary = data.chapters[i]
	title.text = "ARDY    /    %02d    %s" % [i+1, event.intent]
	var owner := ""
	for c in data.chapters:
		if index+1 < c.end:
			break
		if c.status == "confirmed":
			if c.action == "grab":
				owner = "已抓取   " + c.subject
			elif c.action == "stack":
				owner = "已释放   ·   支撑物   " + c.subject
			else:
				owner = "已释放"
	description.text = owner


func position_camera(cam: Camera3D, index: int, angle: float, elevation: float) -> void:
	var center := Vector3(.66,.69,-.84)
	var turn := -.22
	for c in data.chapters:
		if c.action == "carry" and index >= (c.start+c.end)*.5:
			turn = -1.65
			center = Vector3(.18,.74,-1.34)
	cam.position = center + Vector3(0.,(elevation+.22)*4.,-4.).rotated(Vector3.UP, angle+turn)
	cam.look_at(center)

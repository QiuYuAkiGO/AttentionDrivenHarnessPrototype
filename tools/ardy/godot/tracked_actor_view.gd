extends "res://scripts/game/m0a_actor_view.gd"
## Optional M1a presenter. All coordinates below are local to the interpolated actor.
## No collision bodies or gameplay state are changed.

const State = preload("res://scripts/state/m0a_actor_state.gd")

var rig: Node3D
var head: Node3D
var hands: Array[Node3D] = []
var arms: Array[MeshInstance3D] = []
var torso: MeshInstance3D
var original: Array[MeshInstance3D] = []


func update_tracking(actor: State) -> void:
	var active := actor.online and actor.vr and actor.tracker_count > 0
	if not active and rig == null:
		return
	if rig == null:
		_build()
	if rig.visible != active:
		rig.visible = active
		for mesh in original:
			mesh.visible = not active
	if not active:
		_label.position.y = 1.86
		return
	head.position = actor.head_position
	head.quaternion = actor.head_rotation
	_label.position.y = maxf(1.86, head.position.y + 0.24)
	var chest := head.position - Vector3.UP * 0.22
	_segment(torso, Vector3.UP * 0.23, chest)
	for i in 2:
		var has_hands := actor.tracker_count == 3
		hands[i].visible = has_hands
		arms[2*i].visible = has_hands
		arms[2*i+1].visible = has_hands
		if not has_hands:
			continue
		var side := -1.0 if i == 0 else 1.0
		var shoulder := chest + Vector3.RIGHT * side * 0.18
		var wrist := actor.left_position if i == 0 else actor.right_position
		hands[i].position = wrist
		hands[i].quaternion = actor.left_rotation if i == 0 else actor.right_rotation
		# VRlite v1 has no elbow channel. Bend the two segments out and back.
		var span := wrist - shoulder
		var pole := Vector3(side * 0.31, -0.35, 0.46).slide(span.normalized()).normalized() if span.length_squared() > 0.000001 else Vector3.BACK
		var elbow := (shoulder + wrist) * 0.5 + pole * sqrt(maxf(0.0, 0.29*0.29 - span.length_squared()*0.25))
		_segment(arms[2*i], shoulder, elbow)
		_segment(arms[2*i+1], elbow, wrist)


func _build() -> void:
	for child in get_children():
		if child is MeshInstance3D:
			original.append(child)
	rig = Node3D.new()
	rig.visible = false
	add_child(rig)
	torso = _capsule(0.205)
	head = Node3D.new()
	rig.add_child(head)
	var helmet := SphereMesh.new()
	helmet.radius = 0.144
	helmet.height = 0.288
	_part(head, helmet, _material)
	var visor := BoxMesh.new()
	visor.size = Vector3(0.19, 0.056, 0.055)
	_part(head, visor, Player.make_material(Color("182c41"))).position.z = -0.13
	for i in 2:
		var wrist := Node3D.new()
		hands.append(wrist)
		rig.add_child(wrist)
		var palm := BoxMesh.new()
		palm.size = Vector3(0.16, 0.052, 0.09)
		var color := Color("74e7ce") if i == 0 else Color("ffac73")
		_part(wrist, palm, Player.make_material(color)).position.x = -0.075 if i == 0 else 0.075
		arms.append(_capsule(0.055))
		arms.append(_capsule(0.046))


func _part(parent: Node3D, mesh: Mesh, material: Material) -> MeshInstance3D:
	var part := MeshInstance3D.new()
	part.mesh = mesh
	part.material_override = material
	parent.add_child(part)
	return part


func _capsule(radius: float) -> MeshInstance3D:
	var mesh := CapsuleMesh.new()
	mesh.radius = radius
	mesh.height = 1.0
	return _part(rig, mesh, _material)


func _segment(part: MeshInstance3D, a: Vector3, b: Vector3) -> void:
	var axis := b - a
	part.position = (a + b) * 0.5
	part.quaternion = Quaternion(Vector3.UP, axis.normalized()) if axis.length_squared() > 0.000001 else Quaternion.IDENTITY
	part.scale.y = maxf(0.001, axis.length() + (part.mesh as CapsuleMesh).radius * 2.0)

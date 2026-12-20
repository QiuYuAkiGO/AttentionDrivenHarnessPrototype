extends RefCounted
## ARDY joints are in metres after conversion, +X right, +Y up, -Z forward.
## Use rest-bone lengths, not the generated skeleton's longer arm lengths.
var actor
var rig:Skeleton3D
var rest:Dictionary={}
var links:Dictionary={}
var origin_yaw:=0.0
var previous_root:=Vector3.ZERO
var names:Array
var blocked_frames:=0
var owner_side:=""
var grip_offset:=Vector3.ZERO

func bind(walker) -> void:
	actor=walker
	rig=actor.avatar.rig
	for i in rig.get_bone_count():
		rest[rig.get_bone_name(i)]=rig.get_bone_global_rest(i)
	for side in ["Left","Right"]:
		var s:="."+str(side)[0]
		links["Shoulder"+s]=["UpperArm"+s,side+"Shoulder",side+"Arm"]
		links["UpperArm"+s]=["Forearm"+s,side+"Arm",side+"ForeArm"]
		links["Forearm"+s]=["Hand"+s,side+"ForeArm",side+"Hand"]
		links["Hand"+s]=["Middle.01"+s,side+"Hand",side+"HandMiddleEnd"]
		links["Thigh"+s]=["Shin"+s,side+"Leg",side+"Shin"]
		links["Shin"+s]=["Foot"+s,side+"Shin",side+"Foot"]
		links["Foot"+s]=["Toe"+s,side+"Foot",side+"ToeBase"]
	links["Hips"]=["UpperChest","Hips","shoulders"]
	actor.body.show()
	actor.cam.near=.145
	actor.cam.fov=84.
	var id:=rig.find_bone("Head")
	var neck:=rig.get_bone_global_rest(rig.get_bone_parent(id)).basis
	var look:=Basis(Vector3.RIGHT,actor.pitch)
	actor.joints_input.submit({"Head":(neck.inverse()*look*rest.Head.basis).get_rotation_quaternion()})
	actor.joints_input.tick(1./30.)
	eyes()

func bone(key:String) -> Vector3:
	return rig.global_transform*rig.get_bone_global_pose(rig.find_bone(key)).origin

func wrist(side:String) -> Vector3:
	return bone("Hand."+side[0].to_upper())

func palm(side:String) -> Vector3:
	return wrist(side).lerp(bone("Middle.01."+side[0].to_upper()),.83)

func eyes() -> void:
	var head:=rig.get_bone_global_pose(rig.find_bone("Head"))
	var gaze:Basis=rig.global_basis*head.basis*rest.Head.basis.inverse()
	actor.pivot.global_transform=Transform3D(gaze.orthonormalized(),(bone("Eye.L")+bone("Eye.R"))*.5)
	actor.cam.transform=Transform3D.IDENTITY

func begin(clip:Dictionary) -> void:
	origin_yaw=actor.rotation.y
	previous_root=Vector3.ZERO
	names=clip.joints
	blocked_frames=0

func metres(v:Array) -> Vector3:
	return Vector3(v[0],v[1],v[2])*.001

func drive(f:Dictionary) -> bool:
	var root:=metres(f.root_mm)
	var travel:=Basis(Vector3.UP,origin_yaw)*(root-previous_root)
	previous_root=root
	if actor.move_and_collide(travel)!=null:blocked_frames+=1
	actor.move_and_collide(Vector3.DOWN*.016)
	actor.rotation.y=origin_yaw+float(f.yaw_rad)
	var inverse_heading:=Basis(Vector3.UP,-float(f.yaw_rad))
	var positions:={}
	for i in names.size():
		positions[names[i]]=inverse_heading*(metres(f.joints_mm[i])-root)
	positions.shoulders=(positions.LeftShoulder+positions.RightShoulder)*.5
	var q:Array=f.rotations_xyzw[0]
	var deltas:={"Head":Basis(Quaternion(q[0],q[1],q[2],q[3]).normalized())}
	for key in links:
		var pair:Array=links[key]
		var from:Vector3=rest[pair[0]].origin-rest[key].origin
		var to:Vector3=positions[pair[2]]-positions[pair[1]]
		if to.length_squared()>.000001:
			deltas[key]=Basis(Quaternion(from.normalized(),to.normalized()))
	# Undriven parents inherit the closest driven ancestor's change of basis.
	var pose:={}
	for key in deltas:
		var i:=rig.find_bone(key)
		var parent:=rig.get_bone_parent(i)
		var base:=rig.get_bone_global_rest(parent).basis if parent>=0 else Basis.IDENTITY
		while parent>=0:
			var ancestor:=rig.get_bone_name(parent)
			if deltas.has(ancestor):
				base=deltas[ancestor]*base
				break
			parent=rig.get_bone_parent(parent)
		pose[key]=(base.inverse()*deltas[key]*rest[key].basis).get_rotation_quaternion()
	var y:float=(positions.Hips.y/.97-1.)*rest.Hips.origin.y
	if not actor.joints_input.submit(pose,Vector3.UP*y):return false
	actor.joints_input.tick(1./30.)
	eyes()
	return true

func carry(g) -> void:
	if g.held.is_empty():return
	var r:Dictionary=g.held
	var at:=palm(owner_side)+grip_offset
	var tr:=Transform3D(Basis(Vector3.UP,g.yaw)*g.tilted(),at)
	r.body.global_transform=tr
	r.node.transform=r.visual
	g.group.present(tr,1.)

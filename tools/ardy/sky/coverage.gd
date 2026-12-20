extends Node
## Reuse the world's native reachability sweep. Where it normally cancels
## each successful grab, click to put it down on a clear floor and undo.
var suite
var world
var rows:={}
var failures:Array=[]
var total:=0

class CursorSweep extends "res://worlds/sky_island/household_test.gd":
	# Rotate away from the target, then click its projected off-centre pixel.
	# This deliberately fails if the pointer is replaced by a centre ray.
	func click(button:=MOUSE_BUTTON_LEFT) -> void:
		var camera:Camera3D=hero.cam
		var original:=camera.transform
		var focus:=camera.global_position-camera.global_basis.z
		camera.rotate_y(.24)
		var pixel:=camera.unproject_position(focus)
		var middle:=InputEventMouseButton.new()
		middle.button_index=MOUSE_BUTTON_MIDDLE
		middle.pressed=true
		middle.position=pixel
		h._input(middle)
		var action:=InputEventMouseButton.new()
		action.button_index=button
		action.pressed=true
		action.position=pixel
		h._input(action)
		middle.pressed=false
		h._input(middle)
		camera.transform=original

func run(host) -> void:
	world=host
	var cursor:=OS.get_cmdline_user_args().has("--cursor")
	suite=CursorSweep.new() if cursor else preload("res://worlds/sky_island/household_test.gd").new()
	add_child(suite)
	suite.test=self
	suite.h=host
	suite.hero=host.player
	suite.life=host.life
	suite.rest=host.life.seats
	suite.dir=OS.get_environment("ARDY_TEST_OUT")
	if not DirAccess.dir_exists_absolute(suite.dir):
		get_tree().quit(1)
		return
	for r in host.life.records.values():
		if r.category=="item":
			total+=1
			check(host.life.goods.objects.has(r.id),"unregistered "+r.id)
	await suite.access()
	for id in host.life.goods.objects:
		check(rows.has(id),"not tested "+id)
	check(total==rows.size() and total>0,"coverage")
	var report:={"mode":"cursor" if cursor else "centre","items":total,"picked":rows.size(),"placed":0,"restored":0,"failures":failures,"rows":rows}
	for row in rows.values():
		if row.placed:report.placed+=1
		if row.restored:report.restored+=1
	var out:=FileAccess.open(suite.dir.path_join("items.json"),FileAccess.WRITE)
	out.store_string(JSON.stringify(report,"  "))
	out.close()
	print("ITEM TEST ",[total,report.picked,report.placed,report.restored]," failures ",failures.size())
	get_tree().quit(0 if failures.is_empty() else 1)

func check(ok:bool,message:String) -> void:
	if not ok:
		failures.append(message)
		print("FAILED ",message)

func key(code:int) -> void:
	var g=world.life.goods
	if code!=KEY_X or g.held.is_empty():return
	var r:Dictionary=g.held
	var old:Dictionary=g.old_state.duplicate()
	var room_id:String=world.life.where(r.body.global_position)
	var row:={"name":r.label,"asset":r.asset,"placed":false,"restored":false,
		"room":world.life.room_names.get(room_id,room_id)}
	rows[r.id]=row
	for ground:Vector3 in [Vector3(0.,.624,-4.013),Vector3(1.5,.624,-4.013),Vector3(-2.,.624,-4.013)]:
		suite.see(ground,ground+Vector3(.11,0.,-1.247))
		var where:Dictionary=g.placement()
		if where.get("error","no surface")!="":continue
		suite.click()
		row.placed=g.held.is_empty() and r.mode=="placed" and r.body.global_position.distance_to(where.transform.origin)<.001
		if row.placed:
			row.placed_mm=g.mm(r.body.global_position)
			g.rewind(false)
			break
	check(row.placed,"place "+r.id)
	if not g.held.is_empty():g.undo_hold()
	var current:Dictionary=g.state(r)
	row.restored=current.space==old.space and current.support==old.support and current.transform.is_equal_approx(old.transform)
	check(row.restored,"restore "+r.id)

extends "res://worlds/sky_island/visit.gd"
## Two entry points share the same VRlite world. Only the private MCP process
## sets ARDY_ROOM. Offline human play keeps the native controls and save slot.
const GRIP_RADIUS:=.135
const DROP_RADIUS:=.20
const SALON:=Vector3(1.825,.624,-10.52)
const LAB:=Vector3(18.62,5.629,-13.735)
var room:=OS.get_environment("ARDY_ROOM")
var testing:=OS.get_cmdline_user_args().has("--item-coverage")
var pointer:=false
var body_input:=preload("res://ardy/body.gd").new()
var sequence:=0
var directory:=""
var request:Dictionary={}
var clip_frames:Array=[]
var frame_index:=0
var elapsed:=0.
var exposing:=false
var selection:Dictionary={}
var trace:Dictionary={}
var idle_ticks:=0
var recording:=OS.get_cmdline_user_args().has("--record-eyes")
var saving_frame:=false

func restore(path:=STATE_FILE) -> void:
	if room.is_empty() and not testing:super.restore(path)

func save_visit(path:=STATE_FILE) -> void:
	if room.is_empty() and not testing:super.save_visit(path)

func _ready() -> void:
	super._ready()
	if not room.is_empty() or testing or not FileAccess.file_exists(STATE_FILE):
		var salon:=OS.get_cmdline_user_args().has("--salon")
		last_safe=SALON if salon else LAB
		player.position=last_safe
		player.rotation.y=PI*.5 if salon else 0.
		player.pitch=deg_to_rad(-31.)
		player.aim(0.)
		ui.entrance_timer=0.
	if not room.is_empty() or testing:
		audit=true
		sky.live=false
		sky.update_light(0.)
		ui.enabled=false
		ui.hide()
	if not room.is_empty():
		body_input.bind(player)
		process_priority=100
	elif testing:
		var coverage:=preload("res://ardy/coverage.gd").new()
		add_child(coverage)
		coverage.call_deferred("run",self)
	else:
		life.goods.tell("左键拿放   ·   按住中键精确点选   ·   X 归还")

func _process(_dt:float) -> void:
	# The mirror manager can exclude the whole costume when entering its
	# frustum. Keep Kimi's arms in the eye camera without changing the mirror.
	if not room.is_empty():
		player.body.show()
		player.cam.set_cull_mask_value(3,true)

func set_pointer(active:bool) -> void:
	pointer=active
	Input.mouse_mode=Input.MOUSE_MODE_VISIBLE if active or paused else Input.MOUSE_MODE_CAPTURED
	life.goods.pointer_axis=Vector3.ZERO

func _input(event:InputEvent) -> void:
	if not room.is_empty() or not ready_to_save:return
	if pointer and (paused or ui.scope.active or studio.active or nearby_list.visible):
		set_pointer(false)
		Input.mouse_mode=Input.MOUSE_MODE_VISIBLE
	if not (paused or ui.scope.active or studio.active or nearby_list.visible):
		if event is InputEventMouseButton and event.button_index==MOUSE_BUTTON_MIDDLE:
			set_pointer(event.pressed)
			return
		if pointer and (event is InputEventMouseMotion or event is InputEventMouseButton):
			life.goods.pointer_axis=player.cam.project_ray_normal(event.position)
		if pointer and event is InputEventKey and event.pressed:set_pointer(false)
	super._input(event)

func _physics_process(dt:float) -> void:
	if room.is_empty():
		if pointer and not paused:
			life.goods.pointer_axis=player.cam.project_ray_normal(get_viewport().get_mouse_position())
		super._physics_process(dt)
		return
	if FileAccess.file_exists(room.path_join("stop")):
		get_tree().quit()
		return
	if exposing or saving_frame:return
	if request.is_empty():
		idle_ticks+=1
		if idle_ticks>60*240:
			get_tree().quit(2)
			return
		if idle_ticks<5:return
		directory=room.path_join("%02d"%sequence)
		var path:=directory.path_join("request.json")
		if not FileAccess.file_exists(path):return
		request=JSON.parse_string(FileAccess.get_file_as_string(path))
		begin_request()
	if frame_index<clip_frames.size():
		elapsed+=dt
		if elapsed+1e-6<1./30.:return
		elapsed-=1./30.
		if not body_input.drive(clip_frames[frame_index]):
			push_error("Kimi rejected a pose")
			get_tree().quit(3)
			return
		frame_index+=1
		body_input.carry(life.goods)
		if not selection.is_empty() and not trace.committed:try_contact()
		if recording:
			saving_frame=true
			await RenderingServer.frame_post_draw
			var photo:=get_viewport().get_texture().get_image()
			var path:=directory.path_join("frames/%04d.jpg"%frame_index)
			if photo.save_jpg(path,.92)!=OK:
				get_tree().quit(4)
				return
			saving_frame=false
	if frame_index>=clip_frames.size():expose()

func begin_request() -> void:
	clip_frames=[]
	frame_index=0
	elapsed=0.
	selection={}
	var g=life.goods
	trace={"op":request.interaction,"committed":false,"held_before":g.held.get("id",""),
		"frame_start":player.joints_input.frame,"error":"","item_count":g.objects.size()}
	if not FileAccess.file_exists(directory.path_join("motion.json")):return
	if recording:DirAccess.make_dir_recursive_absolute(directory.path_join("frames"))
	var clip:Dictionary=JSON.parse_string(FileAccess.get_file_as_string(directory.path_join("motion.json")))
	clip_frames=clip.frames
	body_input.begin(clip)
	if request.interaction=="none":return
	if request.interaction=="release" and request.point.is_empty():
		if not g.owns_cargo() or request.hand!=body_input.owner_side:
			trace.error="empty_hand"
			return
		selection={"id":g.held.id,"below":true}
		trace.item=g.held.id
		trace.label=g.held.label
		trace.before_mm=g.mm(g.held.body.global_position)
		trace.error="no_surface"
		return
	var u:Dictionary=request.point[0]
	var pixel:=Vector2(u.x,u.y)*.001*get_viewport().get_visible_rect().size
	g.pointer_axis=player.cam.project_ray_normal(pixel)
	if request.interaction=="grab":
		var result:Dictionary=g.pick_result()
		trace.error=result.error
		if not g.held.is_empty():trace.error="hands_full"
		if trace.error=="":
			selection={"id":result.target.id,"point":result.hit}
	elif not g.owns_cargo() or request.hand!=body_input.owner_side:trace.error="empty_hand"
	else:
		var pad:Dictionary=g.placement()
		trace.error=pad.get("error","no_surface")
		if trace.error=="":
			selection={"id":g.held.id,"point":pad.position,"support":pad.support}
	g.pointer_axis=Vector3.ZERO
	if not selection.is_empty():
		trace.item=selection.id
		trace.label=g.objects[selection.id].label
		trace.aim_mm=g.mm(selection.point)
		trace.before_mm=g.mm(g.objects[selection.id].body.global_position)
		trace.error="out_of_hand_range"

func closest_on_prop(item:Dictionary,p:Vector3) -> Vector3:
	var closest:=Vector3.INF
	for node in item.body.get_children():
		if not node is CollisionShape3D or node.disabled:continue
		var q:Vector3=node.to_local(p)
		if node.shape is BoxShape3D:
			var half:Vector3=node.shape.size*.5
			q=q.clamp(-half,half)
		elif node.shape is SphereShape3D:
			q=q.limit_length(node.shape.radius)
		else:continue
		var candidate:Vector3=node.to_global(q)
		if candidate.distance_squared_to(p)<closest.distance_squared_to(p):closest=candidate
	return closest

func try_contact() -> void:
	var g=life.goods
	var r:Dictionary=g.objects[selection.id]
	var p:=body_input.palm(request.hand)
	var grab:bool=request.interaction=="grab"
	var d:float
	var contact:Vector3
	if grab:
		contact=closest_on_prop(r,p)
		if not contact.is_finite():return
		d=contact.distance_to(p)
	else:
		var bottom:Vector3=r.body.global_position-Vector3.UP*g.lift()
		if selection.get("below",false):
			# Explicit release at the final hand position only. No search
			# for free space and no horizontal correction of a missed reach.
			if frame_index!=clip_frames.size():return
			var above:=Vector3.UP*DROP_RADIUS
			var hit:Dictionary=g.ray(bottom+above,bottom-above,1|g.MASK)
			if hit.is_empty() or hit.normal.y<.956:return
			selection.point=hit.position
			trace.aim_mm=g.mm(hit.position)
		d=bottom.distance_to(selection.point)
	var mm:=roundi(d*1000.)
	trace.closest_mm=mini(trace.get("closest_mm",mm),mm)
	if d>(GRIP_RADIUS if grab else DROP_RADIUS):return
	g.pointer_axis=player.cam.global_position.direction_to(selection.point)
	if grab:
		var visible:Dictionary=g.pick()
		if visible.get("id","")==r.id and g.claim(visible):
			body_input.owner_side=request.hand
			# Keep the grasp on the contact face rather than embedding the
			# entire hand at the centre of a large object.
			body_input.grip_offset=r.body.global_position-contact
			body_input.carry(g)
			trace.committed=true
		else:trace.error="blocked"
	else:
		var pad:Dictionary=g.placement()
		var same:bool=selection.get("below",false) or pad.get("support",null)==selection.get("support")
		if same and not pad.is_empty() and pad.position.distance_to(selection.point)<.04 and g.place():
			trace.committed=true
			body_input.owner_side=""
			body_input.grip_offset=Vector3.ZERO
		else:trace.error="surface_changed" if pad.get("error","")=="" else pad.error
	g.pointer_axis=Vector3.ZERO
	if trace.committed:
		trace.error=""
		trace.contact_mm=mm
		trace.contact_frame=frame_index
		trace.contact_palm_mm=g.mm(p)

func expose() -> void:
	exposing=true
	var g=life.goods
	trace.frames=frame_index
	trace.body_visible=player.body.visible and player.cam.get_cull_mask_value(3)
	trace.frame_end=player.joints_input.frame
	trace.held=g.held.get("id","")
	trace.eye_mm=g.mm(player.cam.global_position)
	trace.feet_mm=g.mm(player.position)
	trace.head_forward=g.mm(-player.cam.global_basis.z)
	trace.left_mm=g.mm(body_input.palm("left"))
	trace.right_mm=g.mm(body_input.palm("right"))
	trace.blocked_frames=body_input.blocked_frames if frame_index>0 else 0
	if not selection.is_empty():
		var item:Dictionary=g.objects[selection.id]
		trace.after_mm=g.mm(item.body.global_position)
		trace.mode=item.mode
		trace.support=item.support
	# Let temporal antialiasing converge after the last physical frame.
	for i in 5:await RenderingServer.frame_post_draw
	var photo:=get_viewport().get_texture().get_image()
	if photo.save_png(directory.path_join("eyes.png"))!=OK:
		get_tree().quit(4)
		return
	var file:=FileAccess.open(directory.path_join("world.json"),FileAccess.WRITE)
	file.store_string(JSON.stringify(trace,"  "))
	file.close()
	FileAccess.open(directory.path_join("ready"),FileAccess.WRITE).close()
	sequence+=1
	request={}
	idle_ticks=0
	exposing=false

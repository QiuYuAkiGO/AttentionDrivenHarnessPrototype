extends SceneTree

const View = preload("res://scripts/game/tracked_actor_view.gd")
const State = preload("res://scripts/state/m0a_actor_state.gd")


func _initialize() -> void:
	var actor := State.new()
	var view := View.new()
	view.configure(7, "test", true)
	view.update_tracking(actor)
	assert(view.rig == null)
	actor.vr = true
	actor.tracker_count = 3
	actor.head_position = Vector3(0, 1.60, 0)
	actor.head_rotation = Quaternion(Vector3.RIGHT, -0.4)
	actor.left_position = Vector3(-0.26, 0.95, -0.1)
	actor.right_position = Vector3(0.5, 1.7, -0.25)
	view.update_tracking(actor)
	assert(view.rig.visible and not view.original[0].visible)
	assert(view.head.quaternion.is_equal_approx(actor.head_rotation))
	assert(view.hands[1].position.is_equal_approx(actor.right_position))
	actor.tracker_count = 1
	view.update_tracking(actor)
	assert(view.rig.visible and not view.hands[1].visible and not view.arms[0].visible)
	actor.tracker_count = 0
	view.update_tracking(actor)
	assert(not view.rig.visible and view.original[0].visible)
	view.free()
	print("VRlite tracked view OK")
	quit()

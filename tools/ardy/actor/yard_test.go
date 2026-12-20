package main

import "testing"

func TestHandAimUsesEchoedRootAndYaw(t *testing.T) {
	p := pose{Root: vec3{308, 0, 0}, Yaw: 49152}
	p.Trackers[2] = [3]int16{440, 1394, -730}
	box := propState{Position: vec3{1000, 0, 0}}
	aim := contact(p, 2, "grab", box, 0)
	if aim.Source != "vr_hand" || aim.Origin != (vec3{673, 697, 220}) || aim.Hit != aim.Origin {
		t.Fatalf("expected right grip inside cube, got %+v", aim)
	}
	p.Root[0] -= 100
	miss := contact(p, 2, "grab", box, 0)
	if miss.Origin[0] != 573 || miss.Hit[0] != 650 {
		t.Fatalf("must expose the 77 mm miss to the server: %+v", miss)
	}
}

func TestPlaceVerticallyBelowController(t *testing.T) {
	p := pose{Root: vec3{0, 0, -1320}}
	p.Trackers[1] = [3]int16{-62, 2790, -1360}
	aim := contact(p, 1, "release", propState{}, 700)
	if aim.Origin != (vec3{-31, 1395, -2000}) || aim.Hit != (vec3{-31, 700, -2000}) {
		t.Fatalf("release snapped away from hand %+v", aim)
	}
}

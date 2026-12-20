// Built with VRlite's unmodified Actor v1 transport, pose, trust and state files.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"io"
	"math"
	"os"
	"time"

	"github.com/gorilla/websocket"
)

const actorName = "Harness Body"

type frame struct {
	Root      vec3        `json:"root_mm"`
	Yaw       float64     `json:"yaw_rad"`
	Trackers  [][]float64 `json:"trackers_mm"`
	Rotations [][]float64 `json:"rotations_xyzw"`
}

type report struct {
	Transport   string `json:"transport"`
	Sent        int    `json:"sent"`
	Matched     int    `json:"matched"`
	Corrections int    `json:"root_corrections"`
	Final       bool   `json:"final_echo"`
	Left        bool   `json:"left"`
	echo        io.Writer
}

func (f frame) poseAt(spawn actorState, seq uint16) (pose, error) {
	if f.Root[1] != 0 || math.Hypot(float64(f.Root[0]), float64(f.Root[2])) > 3001 ||
		math.Abs(f.Yaw) > 3.142 || len(f.Trackers) != 3 || len(f.Rotations) != 3 {
		return pose{}, errors.New("invalid body frame")
	}
	s, c := math.Sincos(float64(spawn.Yaw) * (2 * math.Pi / 65536))
	x, z := float64(f.Root[0]), float64(f.Root[2])
	p := pose{Seq: seq, Root: spawn.Root, Flags: 1}
	p.Root[0] += int32(math.Round(c*x + s*z))
	p.Root[2] += int32(math.Round(-s*x + c*z))
	p.Yaw = spawn.Yaw + uint16(int64(math.Round(f.Yaw*(65536/(2*math.Pi)))))
	for j := range 3 {
		if len(f.Trackers[j]) != 3 || len(f.Rotations[j]) != 4 {
			return pose{}, errors.New("missing tracker")
		}
		for k, v := range f.Trackers[j] {
			if math.Abs(v) > 2600 {
				return pose{}, errors.New("tracker out of range")
			}
			p.Trackers[j][k] = int16(math.Round(2 * v))
		}
		var norm float64
		for k, v := range f.Rotations[j] {
			p.Rotation[j][k] = v
			norm += v * v
		}
		if math.Abs(norm-1) > .001 {
			return pose{}, errors.New("invalid rotation")
		}
	}
	return p, nil
}

// The server may correct Root, but a self echo must identify a sent sequence
// and preserve all three tracker positions, orientations and yaw.
func (r *report) check(room *roomState, p pose, sent map[uint16]pose, last int) error {
	accepted, err := room.acceptPose(p)
	if err != nil || !accepted || p.ActorID != room.SelfID {
		return err
	}
	want, ok := sent[p.Seq]
	if !ok || p.Flags != want.Flags || p.Yaw != want.Yaw || p.Trackers != want.Trackers {
		return errors.New("unexpected body echo")
	}
	for j, q := range p.Rotation {
		var dot float64
		for k, v := range q {
			dot += v * want.Rotation[j][k]
		}
		if math.Abs(dot) < .99999 {
			return errors.New("rotation mismatch")
		}
	}
	if p.Root != want.Root {
		r.Corrections++
	}
	// Optional local replay of validated self poses. Nothing from the control
	// channel, invitation, identity or other actors is written.
	if r.echo != nil {
		data, err := encodePose(p)
		if err != nil {
			return err
		}
		if _, err = r.echo.Write(data); err != nil {
			return err
		}
	}
	r.Matched++
	r.Final = int(p.Seq) == last
	return nil
}

func play(ctx context.Context, conn sessionWire, room *roomState, frames []frame, r *report) error {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	events := receive(ctx, conn)
	spawn := room.Actors[room.SelfID]
	sent := make(map[uint16]pose)
	heartbeat := time.NewTicker(time.Second)
	defer heartbeat.Stop()
	const interval = (time.Second + 29) / 30
	tick := time.NewTicker(interval)
	defer tick.Stop()
	deadline := time.NewTimer(time.Duration(len(frames))*interval + 2*time.Second)
	defer deadline.Stop()
	start := time.Now()
	leaving := false
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-deadline.C:
			return errors.New("missing final echo or leave")
		case <-heartbeat.C:
			if !leaving {
				if err := sendJSON(conn, map[string]any{"type": "ping", "ts": time.Since(start).Milliseconds()}); err != nil {
					return err
				}
			}
		case <-tick.C:
			// Skip missed samples, never burst old frames after a stall.
			i := min(len(frames)-1, max(0, int(time.Since(start)/interval)-1))
			seq := uint16(i + 1)
			if _, ok := sent[seq]; ok {
				continue
			}
			p, err := frames[i].poseAt(spawn, seq)
			if err != nil {
				return err
			}
			data, err := encodePose(p)
			if err != nil {
				return err
			}
			if err = conn.SetWriteDeadline(time.Now().Add(writeTimeout)); err != nil {
				return err
			}
			if err = conn.WriteMessage(websocket.BinaryMessage, data); err != nil {
				return err
			}
			sent[seq] = p
			r.Sent++
			if i == len(frames)-1 {
				tick.Stop()
			}
		case ev, ok := <-events:
			if !ok {
				return errors.New("unexpected EOF")
			}
			if ev.Err != nil {
				if leaving && normalLeave(ev.Err) {
					r.Left = true
					return nil
				}
				return ev.Err
			}
			if leaving {
				continue
			}
			if c := ev.Control; c != nil {
				switch c.Type {
				case "world.state_patch":
					if _, err := room.apply(*c, actorName); err != nil {
						return err
					}
				case "pong", "chat.message":
				case "error":
					if c.Code != "rate_limited" || c.Scope != "pose" {
						return errors.New("server rejected session")
					}
				default:
					return errors.New("unexpected control")
				}
			}
			if ev.Pose != nil {
				ev.Datagram = []pose{*ev.Pose}
			}
			for _, p := range ev.Datagram {
				if err := r.check(room, p, sent, len(frames)); err != nil {
					return err
				}
			}
			if r.Final {
				if err := sendJSON(conn, map[string]any{"type": "room.leave"}); err != nil {
					return err
				}
				leaving = true
				deadline.Reset(2 * time.Second)
			}
		}
	}
}

func run(dir, echoPath string) error {
	var request struct {
		Invite string  `json:"invite"`
		Frames []frame `json:"frames"`
	}
	decoder := json.NewDecoder(io.LimitReader(os.Stdin, 256*1024))
	decoder.DisallowUnknownFields()
	if dir == "" || decoder.Decode(&request) != nil || decoder.Decode(new(any)) != io.EOF ||
		len(request.Frames) < 30 || len(request.Frames) > 180 {
		return errors.New("invalid request")
	}
	for i, f := range request.Frames {
		if _, err := f.poseAt(actorState{}, uint16(i+1)); err != nil {
			return err
		}
	}
	inv, err := parseInvite(request.Invite)
	if err != nil {
		return err
	}
	lease, err := lockProfile(dir)
	if err != nil {
		return err
	}
	defer lease.Close()
	id, err := loadIdentity(dir)
	if err != nil {
		return err
	}
	if err = id.checkBinding(inv); err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	conn, _, link, err := connect(ctx, inv, "auto")
	if err != nil {
		return err
	}
	defer conn.Close()
	if err = id.saveBinding(inv); err != nil {
		return err
	}
	snapshot, err := authenticate(conn, inv, id, actorName)
	if err != nil {
		return err
	}
	var room roomState
	if _, err = room.apply(snapshot, actorName); err != nil {
		return err
	}
	result := report{Transport: link.protocol}
	if echoPath != "" {
		file, err := os.OpenFile(echoPath, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return err
		}
		defer file.Close()
		result.echo = file
	}
	if err = play(ctx, conn, &room, request.Frames, &result); err != nil {
		sendJSON(conn, map[string]any{"type": "room.leave"})
		return err
	}
	return json.NewEncoder(os.Stdout).Encode(result)
}

func main() {
	dir := flag.String("identity-dir", "", "dedicated VRlite Actor profile")
	echo := flag.String("echo-file", "", "write verified VRlite self pose records to a new local file")
	session := flag.Bool("yard-session", false, "loopback only: keep one Actor in the yard for multiple body clips")
	flag.Parse()
	if *session && flag.NArg() == 0 {
		if err := yardSession(*dir, *echo); err != nil {
			os.Stderr.WriteString("yard session stopped: " + err.Error() + "\n")
			os.Exit(1)
		}
		return
	}
	if flag.NArg() != 0 || run(*dir, *echo) != nil {
		os.Exit(1)
	}
}

package testkit

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"

	ankka "github.com/ankka-cloud/ankka-go"
	"github.com/ankka-cloud/ankka-go/internal/pb"
)

// ---- a person, and a service acting for one, on a request to the integration kit ----

const (
	// localCallerToken is the secret a sidecar outside a cluster takes a caller's or a principal's
	// name on, and answers the desk's own routes for. The kit makes one unless Env gives it.
	localCallerToken = "ANKKA_LOCAL_CALLER_TOKEN"
	// localPrincipal is the header that names a request's principal.
	localPrincipal = "X-Ankka-Local-Principal"
)

func callerToken() string {
	b := make([]byte, 32)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// principalJSON is a principal as the runtime reads one; what is absent is left out.
type principalJSON struct {
	Subject       string            `json:"subject"`
	Name          string            `json:"name,omitempty"`
	Email         string            `json:"email,omitempty"`
	EmailVerified bool              `json:"emailVerified,omitempty"`
	Roles         []string          `json:"roles,omitempty"`
	Claims        map[string]string `json:"claims,omitempty"`
	Issuer        string            `json:"issuer,omitempty"`
	Acting        *actingJSON       `json:"acting,omitempty"`
}

type actingJSON struct {
	Project   string `json:"project"`
	Service   string `json:"service"`
	Leave     string `json:"leave"`
	Reference string `json:"reference"`
	Allows    string `json:"allows"`

	Services []serviceJSON `json:"services,omitempty"`
}

type serviceJSON struct {
	Project string `json:"project"`
	Name    string `json:"name"`
}

// principalHeader names p to a sidecar holding token.
func principalHeader(token string, p ankka.Principal) http.Header {
	out := principalJSON{Subject: p.Subject, Name: p.Name, Email: p.Email, EmailVerified: p.EmailVerified, Roles: p.Roles, Claims: p.Claims, Issuer: p.Issuer}
	if a := p.Acting; a != nil {
		out.Acting = &actingJSON{Project: a.Project, Service: a.Service, Leave: a.Leave, Reference: a.Reference, Allows: a.Allows}
		for _, s := range a.Services {
			out.Acting.Services = append(out.Acting.Services, serviceJSON(s))
		}
	}
	// Strings, a bool and maps of strings: nothing here can fail to be written.
	data, _ := json.Marshal(out)
	h := http.Header{}
	h.Set(localPrincipal, token+" "+base64.RawURLEncoding.EncodeToString(data))
	return h
}

// PersonHeader is the header that makes a request to the kit's service arrive signed in as the
// person subject, where a route's ACL authenticates, with no issuer to sign a token. issuer is the
// service's own name for the issuer they signed in with, one the route's Authenticate names; with
// says more about them.
func (k *Kit) PersonHeader(subject, issuer string, with ...func(*ankka.Principal)) http.Header {
	p := ankka.Principal{Subject: subject, Issuer: issuer}
	for _, f := range with {
		f(&p)
	}
	return principalHeader(k.opts.env[localCallerToken], p)
}

// ActingOption is an option of ActingHeader.
type ActingOption func(*ankka.Acting)

// ChangesAt makes the leave one that allows changes at services. It opens a GET route and one marked
// ChangesForPerson when one of them is the service under test, Kit.ServiceRef, and nothing when none
// is.
func ChangesAt(services ...ankka.ServiceRef) ActingOption {
	return func(a *ankka.Acting) { a.Allows, a.Services = ankka.LeaveAllowsChange, services }
}

// ActingHeader is the header that makes a request arrive from service of project, acting for the
// person subject under a leave whose reference is reference: a read-only one, unless ChangesAt is
// given. The route answers it as it would in a cluster: a read-only leave opens a GET route and one
// marked OnlyReads.
func (k *Kit) ActingHeader(subject, issuer, project, service, reference string, opts ...ActingOption) http.Header {
	return k.PersonHeader(subject, issuer, func(p *ankka.Principal) {
		p.Acting = &ankka.Acting{Project: project, Service: service, Leave: "leave-" + reference, Reference: reference, Allows: ankka.LeaveAllowsRead}
		for _, f := range opts {
			f(p.Acting)
		}
	})
}

const (
	serviceProject = "ANKKA_SERVICE_PROJECT"
	serviceName    = "ANKKA_SERVICE_NAME"
)

// ServiceRef is the service under test as a leave that allows changes names it: local/service,
// unless Env gives ANKKA_SERVICE_PROJECT or ANKKA_SERVICE_NAME.
func (k *Kit) ServiceRef() ankka.ServiceRef {
	return ankka.ServiceRef{Project: k.opts.env[serviceProject], Name: k.opts.env[serviceName]}
}

// ---- answering the integration kit's leaves ----

// Leaves are the people the kit's service asks for a leave. The service asks as it would of the
// control plane, the test answers for the person, and the tokens the service then takes are signed.
// There is no control plane behind it: LeaveReads answers nothing read, and ReadControlPlane a
// refusal. The sidecar keeps the leaves in memory: Restart forgets every one.
type Leaves struct{ kit *Kit }

// Leaves answers, for a person, the leaves the kit's service asks for.
func (k *Kit) Leaves() *Leaves { return &Leaves{kit: k} }

// LeaveAsked is a leave the service asked for, and the code that answers it. Organizations is nil
// when it reaches every organization of the person. Allows is ankka.LeaveAllowsRead, or
// ankka.LeaveAllowsChange at Services.
type LeaveAsked struct {
	Code          string
	Project       string
	Service       string
	Reference     string
	Organizations []string
	Allows        string
	Services      []ankka.ServiceRef
	OpenUntil     time.Time
}

func (l *Leaves) desk(ctx context.Context, method, path string, body, into any) error {
	h := l.kit.HTTP()
	if h == nil {
		return errors.New("the kit is not started")
	}
	var reader io.Reader
	if body != nil {
		data, err := json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(data)
	}
	req, err := http.NewRequestWithContext(ctx, method, h.BaseURL+"/_ankka/desk"+path, reader)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+l.kit.opts.env[localCallerToken])
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	res, err := h.client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	text, err := io.ReadAll(res.Body)
	if err != nil {
		return err
	}
	if res.StatusCode/100 != 2 {
		var problem struct {
			Error string `json:"error"`
		}
		if json.Unmarshal(text, &problem) == nil && problem.Error != "" {
			return fmt.Errorf("the desk refused (%d): %s", res.StatusCode, problem.Error)
		}
		return fmt.Errorf("the desk answered %d: %s", res.StatusCode, text)
	}
	if into == nil {
		return nil
	}
	if err := json.Unmarshal(text, into); err != nil {
		return fmt.Errorf("the desk answered %s: %w", text, err)
	}
	return nil
}

// Next is the oldest leave asked for that Next has not answered with yet. It waits for one, up to
// thirty seconds or until ctx ends.
func (l *Leaves) Next(ctx context.Context) (*LeaveAsked, error) {
	ctx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	for {
		var open []struct {
			Code          string        `json:"code"`
			Service       serviceJSON   `json:"service"`
			Allows        string        `json:"allows"`
			Services      []serviceJSON `json:"services"`
			Reference     string        `json:"reference"`
			OpenUntil     time.Time     `json:"openUntil"`
			Organizations []string      `json:"organizations"`
		}
		if err := l.desk(ctx, http.MethodGet, "/requests", nil, &open); err != nil {
			return nil, fmt.Errorf("waiting for the service to ask for a leave: %w", err)
		}
		for _, r := range open {
			if l.kit.firstSeen(r.Code) {
				asked := &LeaveAsked{Code: r.Code, Project: r.Service.Project, Service: r.Service.Name, Reference: r.Reference, Organizations: r.Organizations, Allows: r.Allows, OpenUntil: r.OpenUntil}
				for _, s := range r.Services {
					asked.Services = append(asked.Services, ankka.ServiceRef(s))
				}
				return asked, nil
			}
		}
		select {
		case <-ctx.Done():
			return nil, fmt.Errorf("the service asked for no leave: %w", ctx.Err())
		case <-time.After(100 * time.Millisecond):
		}
	}
}

// firstSeen reports whether Next has not answered with code before, and keeps that it has.
func (k *Kit) firstSeen(code string) bool {
	k.mu.Lock()
	defer k.mu.Unlock()
	if k.askedSeen[code] {
		return false
	}
	if k.askedSeen == nil {
		k.askedSeen = map[string]bool{}
	}
	k.askedSeen[code] = true
	return true
}

// Give gives the leave asked for under code, as person, and answers the leave's id.
func (l *Leaves) Give(ctx context.Context, code, person string) (string, error) {
	var given struct {
		ID string `json:"id"`
	}
	err := l.desk(ctx, http.MethodPost, "/requests/"+url.PathEscape(code)+"/give", map[string]string{"subject": person}, &given)
	return given.ID, err
}

// Decline declines the leave asked for under code.
func (l *Leaves) Decline(ctx context.Context, code string) error {
	return l.desk(ctx, http.MethodPost, "/requests/"+url.PathEscape(code)+"/decline", nil, nil)
}

// End ends leave, as the person who gave it. A token the service already took under it is handed out
// again until ten seconds before its life ends, as in a cluster; no new one is given.
func (l *Leaves) End(ctx context.Context, leave string) error {
	return l.desk(ctx, http.MethodPost, "/leaves/"+url.PathEscape(leave)+"/end", nil, nil)
}

// ---- the unit kits' leaves ----

func serviceRefs(refs []ankka.ServiceRef) []*pb.ServiceRef {
	var out []*pb.ServiceRef
	for _, r := range refs {
		out = append(out, &pb.ServiceRef{Project: r.Project, Name: r.Name})
	}
	return out
}

// scriptedLeave is one AnswerLeave, as one kit has it.
type scriptedLeave struct {
	LeaveAnswer
	reference string
	ended     bool
	// saysNothing is whether the test left out what the leave allows: it is then what was asked for.
	saysNothing bool
}

func scriptedLeaves(answers map[string]LeaveAnswer) []*scriptedLeave {
	var out []*scriptedLeave
	for _, reference := range sortedKeys(answers) {
		l := &scriptedLeave{LeaveAnswer: answers[reference], reference: reference}
		if l.Standing.Allows == "" {
			l.saysNothing, l.Standing.Allows = true, ankka.LeaveAllowsRead
			if len(l.Standing.Services) > 0 {
				l.saysNothing, l.Standing.Allows = false, ankka.LeaveAllowsChange
			}
		}
		if l.Code == "" {
			l.Code = "code-" + reference
		}
		if l.Standing.State == "" {
			l.Standing.State = ankka.LeaveOpen
		}
		if l.Standing.State == ankka.LeaveGiven && l.Standing.Leave == "" {
			l.Standing.Leave = "leave-" + reference
		}
		out = append(out, l)
	}
	return out
}

// leave is the scripted leave which picks, or the refusal a call about it is answered.
func (s *standIn) leave(what string, which func(*scriptedLeave) bool) (*scriptedLeave, *pb.Error) {
	for _, l := range s.leaves {
		if which(l) {
			return l, leaveRefusal(l.Refused)
		}
	}
	return nil, &pb.Error{Code: pb.ErrorCode_INTERNAL, Message: what + " was not stubbed; give the kit testkit.AnswerLeave(reference, ...), or use the integration kit"}
}

func leaveRefusal(err error) *pb.Error {
	var refused *ankka.LeaveRefusedError
	switch {
	case err == nil:
		return nil
	case errors.As(err, &refused):
		return &pb.Error{Code: pb.ErrorCode(refused.Code), Message: refused.Message}
	}
	return &pb.Error{Code: pb.ErrorCode_UNAVAILABLE, Message: err.Error()}
}

// given is the leave with this id, once it was given.
func (s *standIn) given(id string) (*scriptedLeave, *pb.Error) {
	return s.leave(fmt.Sprintf("the leave %q", id), func(l *scriptedLeave) bool {
		return l.Standing.State == ankka.LeaveGiven && l.Standing.Leave == id
	})
}

// AskLeave answers from the kit's AnswerLeave answers.
func (s *standIn) AskLeave(_ context.Context, req *pb.AskLeaveRequest) (*pb.AskLeaveReply, error) {
	l, refused := s.leave(fmt.Sprintf("a leave with the reference %q", req.GetReference()), func(l *scriptedLeave) bool { return l.reference == req.GetReference() })
	if refused != nil {
		return &pb.AskLeaveReply{Reply: &pb.AskLeaveReply_Error{Error: refused}}, nil
	}
	s.mu.Lock()
	if l.saysNothing {
		l.Standing.Allows, l.Standing.Services = req.GetAllows(), nil
		for _, r := range req.GetServices() {
			l.Standing.Services = append(l.Standing.Services, ankka.ServiceRef{Project: r.GetProject(), Name: r.GetName()})
		}
	}
	s.mu.Unlock()
	asked := &pb.LeaveAsked{Code: l.Code, OpenUntilMillis: time.Now().Add(10 * time.Minute).UnixMilli()}
	return &pb.AskLeaveReply{Reply: &pb.AskLeaveReply_Asked{Asked: asked}}, nil
}

var protoLeaveStates = map[ankka.LeaveState]pb.LeaveState{
	ankka.LeaveOpen:     pb.LeaveState_LEAVE_OPEN,
	ankka.LeaveGiven:    pb.LeaveState_LEAVE_GIVEN,
	ankka.LeaveDeclined: pb.LeaveState_LEAVE_DECLINED,
	ankka.LeaveLapsed:   pb.LeaveState_LEAVE_LAPSED,
}

// LeaveOutcome answers from the kit's AnswerLeave answers.
func (s *standIn) LeaveOutcome(_ context.Context, req *pb.LeaveOutcomeRequest) (*pb.LeaveOutcomeReply, error) {
	l, refused := s.leave(fmt.Sprintf("a leave asked for under the code %q", req.GetCode()), func(l *scriptedLeave) bool { return l.Code == req.GetCode() })
	if refused != nil {
		return &pb.LeaveOutcomeReply{Reply: &pb.LeaveOutcomeReply_Error{Error: refused}}, nil
	}
	standing := &pb.LeaveStanding{State: protoLeaveStates[l.Standing.State]}
	if l.Standing.State == ankka.LeaveGiven {
		bound := l.Standing.Bound.UnixMilli()
		standing.Leave, standing.BoundMillis = &l.Standing.Leave, &bound
		standing.Person = &pb.LeavePerson{Subject: l.Standing.Person.Subject}
		standing.Allows, standing.Services = s.allowed(l)
		if l.Standing.Person.Display != "" {
			standing.Person.Display = &l.Standing.Person.Display
		}
	}
	return &pb.LeaveOutcomeReply{Reply: &pb.LeaveOutcomeReply_Standing{Standing: standing}}, nil
}

// allowed is what l allows, and where, which asking may have said.
func (s *standIn) allowed(l *scriptedLeave) (string, []*pb.ServiceRef) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return l.Standing.Allows, serviceRefs(l.Standing.Services)
}

// standing is the leave with this id, refused in the platform's words once the handler ended it.
func (s *standIn) standing(id string) (*scriptedLeave, *pb.Error) {
	l, refused := s.given(id)
	if refused != nil {
		return nil, refused
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if l.ended {
		return nil, &pb.Error{Code: pb.ErrorCode_CONFLICT, Message: "the leave was ended by the service"}
	}
	return l, nil
}

// LeaveToken answers a token under a leave AnswerLeave says was given.
func (s *standIn) LeaveToken(_ context.Context, req *pb.LeaveTokenRequest) (*pb.LeaveTokenReply, error) {
	l, refused := s.standing(req.GetLeave())
	if refused != nil {
		return &pb.LeaveTokenReply{Reply: &pb.LeaveTokenReply_Error{Error: refused}}, nil
	}
	life := 5 * time.Minute
	if allows, _ := s.allowed(l); allows == ankka.LeaveAllowsChange {
		life = time.Minute
	}
	token := &pb.TokenUnderLeave{Token: "token-under-" + req.GetLeave(), ExpiresAtMillis: time.Now().Add(life).UnixMilli()}
	return &pb.LeaveTokenReply{Reply: &pb.LeaveTokenReply_Token{Token: token}}, nil
}

// EndLeave ends a leave AnswerLeave says was given.
func (s *standIn) EndLeave(_ context.Context, req *pb.EndLeaveRequest) (*pb.EndLeaveReply, error) {
	l, refused := s.given(req.GetLeave())
	if refused != nil {
		return &pb.EndLeaveReply{Error: refused}, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	l.ended = true
	return &pb.EndLeaveReply{}, nil
}

// LeaveReads answers the counts AnswerLeave gives.
func (s *standIn) LeaveReads(_ context.Context, req *pb.LeaveReadsRequest) (*pb.LeaveReadsReply, error) {
	l, refused := s.given(req.GetLeave())
	if refused != nil {
		return &pb.LeaveReadsReply{Error: refused}, nil
	}
	out := &pb.LeaveReadsReply{}
	for _, r := range l.Reads {
		out.Readings = append(out.Readings, &pb.LeaveReading{Reading: r.Reading, Answered: r.Answered, Refused: r.Refused})
	}
	return out, nil
}

// LeaveChanges answers the counts AnswerLeave gives, for every service the leave names.
func (s *standIn) LeaveChanges(_ context.Context, req *pb.LeaveChangesRequest) (*pb.LeaveChangesReply, error) {
	l, refused := s.given(req.GetLeave())
	if refused != nil {
		return &pb.LeaveChangesReply{Error: refused}, nil
	}
	allows, services := s.allowed(l)
	if allows != ankka.LeaveAllowsChange {
		return &pb.LeaveChangesReply{Error: &pb.Error{Code: pb.ErrorCode_NOT_FOUND, Message: "no such leave"}}, nil
	}
	out := &pb.LeaveChangesReply{}
	for _, r := range services {
		told := &pb.ServiceChanges{Project: r.GetProject(), Name: r.GetName()}
		for _, c := range l.Changes {
			if c.Service.Project == r.GetProject() && c.Service.Name == r.GetName() {
				told.Answered, told.Refused = c.Answered, c.Refused
			}
		}
		out.Services = append(out.Services, told)
	}
	return out, nil
}

// ControlPlaneRead answers from AnswerLeave's ControlPlane.
func (s *standIn) ControlPlaneRead(_ context.Context, req *pb.ControlPlaneReadRequest) (*pb.ControlPlaneReadReply, error) {
	l, refused := s.standing(req.GetLeave())
	if refused == nil {
		if allows, _ := s.allowed(l); allows == ankka.LeaveAllowsChange {
			refused = &pb.Error{Code: pb.ErrorCode_FORBIDDEN, Message: "a leave that allows changes opens nothing of the control plane"}
		}
	}
	if refused == nil && l.ControlPlane == nil {
		refused = &pb.Error{Code: pb.ErrorCode_INTERNAL, Message: "a read of the control plane was not stubbed; set ControlPlane of the LeaveAnswer given to testkit.AnswerLeave"}
	}
	if refused != nil {
		return &pb.ControlPlaneReadReply{Reply: &pb.ControlPlaneReadReply_Error{Error: refused}}, nil
	}
	res, err := l.ControlPlane(req.GetPath())
	if err == nil && res == nil {
		err = errors.New("the answer for " + req.GetPath() + " was nil")
	}
	if err != nil {
		return &pb.ControlPlaneReadReply{Reply: &pb.ControlPlaneReadReply_Error{Error: leaveRefusal(err)}}, nil
	}
	return &pb.ControlPlaneReadReply{Reply: &pb.ControlPlaneReadReply_Response{Response: responseOf(res)}}, nil
}

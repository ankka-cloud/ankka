package samples

import (
	"context"
	"net/http"
	"testing"

	ankka "github.com/ankka-cloud/ankka-go"
	"github.com/ankka-cloud/ankka-go/testkit"
)

func TestARouteReadsThePersonAndTheServiceActingForThem(t *testing.T) {
	ctx := context.Background()
	kit := testkit.Endpoint(OrdersEndpoint)
	defer kit.Close()
	ada := ankka.Principal{Subject: "ada", Issuer: "corp"}
	if r := kit.Do(ctx, testkit.Request{Method: http.MethodGet, Path: "/orders/", Principal: &ada}); r.Text() != "the orders of ada" {
		t.Fatalf("the person was answered %d %q", r.Status, r.Text())
	}
	ada.Acting = &ankka.Acting{Project: "meetings", Service: "smith", Leave: "leave-1", Reference: "meeting-42", Allows: ankka.LeaveAllowsRead}
	if r := kit.Do(ctx, testkit.Request{Method: http.MethodGet, Path: "/orders/", Principal: &ada}); r.Text() != "the orders of ada, for meetings/smith (meeting-42)" {
		t.Fatalf("the service acting for them was answered %d %q", r.Status, r.Text())
	}
}

func TestAnAssistantAsksForALeaveReadsUnderItAndEndsIt(t *testing.T) {
	ctx := context.Background()
	var sent string
	kit := testkit.EndpointWith(MeetingsEndpoint,
		testkit.AnswerLeave("meeting-42", testkit.LeaveAnswer{Standing: ankka.LeaveStanding{
			State: ankka.LeaveGiven, Leave: "leave-1", Person: ankka.LeavePerson{Subject: "ada"}}}),
		testkit.AnswerService("orders", func(r ankka.ServiceRequest) (*ankka.ServiceResponse, error) {
			sent = r.Headers.Get("Authorization")
			return &ankka.ServiceResponse{Status: 200, ContentType: "text/plain", Body: []byte("two pens")}, nil
		}))
	defer kit.Close()
	as := func(person, method, path string) *testkit.Response {
		return kit.Do(ctx, testkit.Request{Method: method, Path: path,
			Principal: &ankka.Principal{Subject: person, Issuer: "corp"}})
	}
	code := as("ada", http.MethodPost, "/meetings/meeting-42/leave").Text()
	if r := as("ada", http.MethodGet, "/meetings/leaves/"+code); r.Text() != "given" {
		t.Fatalf("the code %q answered %d %q", code, r.Status, r.Text())
	}
	// Another person who learned the code reads nothing of hers, and ends nothing.
	for _, r := range []*testkit.Response{
		as("bob", http.MethodGet, "/meetings/orders/"+code), as("bob", http.MethodDelete, "/meetings/leaves/"+code),
	} {
		if r.Status != 403 || sent != "" {
			t.Fatalf("another person was answered %d %q, and %q was sent", r.Status, r.Text(), sent)
		}
	}
	if r := as("ada", http.MethodGet, "/meetings/orders/"+code); r.Text() != "two pens" || sent != "Bearer token-under-leave-1" {
		t.Fatalf("the orders answered %d %q to %q", r.Status, r.Text(), sent)
	}
	if r := as("ada", http.MethodDelete, "/meetings/leaves/"+code); r.Status != 204 {
		t.Fatalf("ending answered %d %s", r.Status, r.Text())
	}
	if r := as("ada", http.MethodGet, "/meetings/orders/"+code); r.Status != 409 || r.Text() != "the leave was ended by the service" {
		t.Fatalf("a call under an ended leave answered %d %q", r.Status, r.Text())
	}
}

func TestAnAssistantPlacesAnOrderUnderALeaveThatAllowsChanges(t *testing.T) {
	ctx := context.Background()
	var sent ankka.ServiceRequest
	status := 200
	kit := testkit.EndpointWith(ErrandsEndpoint,
		testkit.AnswerLeave("errand-7", testkit.LeaveAnswer{
			Standing: ankka.LeaveStanding{State: ankka.LeaveGiven, Leave: "leave-1", Person: ankka.LeavePerson{Subject: "ada"}},
			Changes:  []ankka.ServiceChanges{{Service: orders, Answered: 1, Refused: 2}}}),
		testkit.AnswerService("shop/orders", func(r ankka.ServiceRequest) (*ankka.ServiceResponse, error) {
			sent = r
			return &ankka.ServiceResponse{Status: status, ContentType: "text/plain", Body: []byte("the orders service's answer")}, nil
		}))
	defer kit.Close()
	as := func(person, method, path string, body any) *testkit.Response {
		return kit.Do(ctx, testkit.Request{Method: method, Path: path, Body: body,
			Principal: &ankka.Principal{Subject: person, Issuer: "corp"}})
	}
	code := as("ada", http.MethodPost, "/errands/errand-7/leave", nil).Text()
	if r := as("bob", http.MethodPost, "/errands/orders/"+code, "pens"); r.Status != 403 || sent.Path != "" {
		t.Fatalf("another person was answered %d %q, and %+v was sent", r.Status, r.Text(), sent)
	}
	if r := as("ada", http.MethodPost, "/errands/orders/"+code, "pens"); r.Text() != "the orders service's answer" {
		t.Fatalf("placing answered %d %q", r.Status, r.Text())
	}
	if sent.Method != http.MethodPost || sent.Path != "/orders/" || string(sent.Body) != "pens" || sent.Headers.Get("Authorization") != "Bearer token-under-leave-1" {
		t.Fatalf("sent %+v", sent)
	}
	status = 403
	if r := as("ada", http.MethodPost, "/errands/orders/"+code, "pens"); r.Status != 403 {
		t.Fatalf("a refused order answered %d %q", r.Status, r.Text())
	}
	if r := as("ada", http.MethodGet, "/errands/changes/"+code, nil); r.Text() != "shop/orders: 1 made, 2 refused" {
		t.Fatalf("the counts answered %d %q", r.Status, r.Text())
	}
}

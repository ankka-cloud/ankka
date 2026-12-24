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
	code := kit.Post(ctx, "/meetings/meeting-42/leave", ankka.Unit{}).Text()
	leave := kit.Get(ctx, "/meetings/leaves/"+code).Text()
	if leave != "leave-1" {
		t.Fatalf("the code %q gave the leave %q", code, leave)
	}
	if r := kit.Get(ctx, "/meetings/orders/"+leave); r.Text() != "two pens" || sent != "Bearer token-under-leave-1" {
		t.Fatalf("the orders answered %d %q to %q", r.Status, r.Text(), sent)
	}
	if r := kit.Delete(ctx, "/meetings/leaves/"+leave); r.Status != 204 {
		t.Fatalf("ending answered %d %s", r.Status, r.Text())
	}
	if r := kit.Get(ctx, "/meetings/orders/"+leave); r.Status != 409 || r.Text() != "the leave was ended by the service" {
		t.Fatalf("a call under an ended leave answered %d %q", r.Status, r.Text())
	}
}

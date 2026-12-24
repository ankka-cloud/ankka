"""A service acting for a person, from both sides: the orders service, which a person reads and a
service acting for them may read too, and the meetings service, which asks a person's leave and
reads their orders under it."""

from __future__ import annotations

from ankka import (
    Acl,
    Endpoint,
    HttpProblem,
    LeaveDeclined,
    LeaveGiven,
    LeaveLapsed,
    LeaveRefused,
    get,
    post,
)


class OrdersEndpoint(Endpoint):
    prefix = "/orders"
    acl = Acl.AUTHENTICATED

    # docs:start acting-service
    @get("/")
    def orders(self) -> str:
        """The person is the principal either way; ``acting`` is the service that asked for them."""
        person = self.request.principal
        assert person is not None, "an authenticated route is handed its principal"
        if person.acting is None:
            return f"orders of {person.subject}"
        acting = person.acting
        return f"orders of {person.subject}, read by {acting.project}/{acting.service} for {acting.reference}"
    # docs:end acting-service

    # docs:start acting-marks
    # A read-only leave opens every GET. It opens a route of another method only when the route says
    # that it changes nothing.
    @post("/search", only_reads=True)
    def search(self, words: str) -> str:
        return f"orders matching {words}"

    # For the person alone: a service acting for them is refused, whatever its leave allows.
    @get("/payment-methods", refuses_acting=True)
    def payment_methods(self) -> str:
        return "visa"
    # docs:end acting-marks

    @post("/")
    def place(self) -> str:
        return "placed"


class MeetingsEndpoint(Endpoint):
    prefix = "/meetings"
    acl = Acl.AUTHENTICATED

    # docs:start acting-leaves
    @post("/{meeting}/leave")
    async def ask(self, meeting: str) -> str:
        """Asks for a leave. The person is shown the code, and answers it where they are signed in."""
        asked = await self.leaves.ask(meeting)
        return asked.code

    @get("/leaves/{code}")
    async def outcome(self, code: str) -> str:
        outcome = await self.leaves.outcome(code)
        match outcome:
            case LeaveGiven(leave, person, bound):
                return f"{person.subject} gave {leave}, until {bound:%H:%M}"
            case LeaveDeclined():
                return "declined"
            case LeaveLapsed():
                return "nobody answered in time"
            case _:
                return "not answered yet"

    @get("/orders/{leave}")
    async def orders(self, leave: str) -> str:
        """The person's orders, as the orders service answers them to the person."""
        try:
            return await self.leaves.acting(leave).service("orders").get_text("/orders/")
        except LeaveRefused as refused:  # the leave has ended: ``reason`` says how
            raise HttpProblem(409, refused.reason) from refused

    @post("/leaves/{leave}/end")
    async def end(self, leave: str) -> str:
        await self.leaves.end(leave)
        return "ended"
    # docs:end acting-leaves

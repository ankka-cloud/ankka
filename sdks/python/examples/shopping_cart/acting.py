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

    # docs:start acting-change-route
    # A service acting for a person may place an order for them, under a leave that allows changes and
    # names this service. A read-only leave is refused here, and so is one that names other services.
    @post("/", changes_for_person=True)
    def place(self) -> str:
        return "placed"
    # docs:end acting-change-route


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
            case LeaveGiven(_, person, bound):
                return f"{person.subject} gave it, until {bound:%H:%M}"
            case LeaveDeclined():
                return "declined"
            case LeaveLapsed():
                return "nobody answered in time"
            case _:
                return "not answered yet"

    async def _given_by_caller(self, code: str) -> str:
        """The leave given under a code, to the person who gave it and to nobody else."""
        outcome = await self.leaves.outcome(code)
        caller = self.request.principal
        if isinstance(outcome, LeaveGiven) and caller and outcome.person.subject == caller.subject:
            return outcome.leave
        raise HttpProblem(403, "you gave no leave under this code")

    @get("/orders/{code}")
    async def orders(self, code: str) -> str:
        """The person's orders, as the orders service answers them to the person."""
        leave = await self._given_by_caller(code)
        try:
            return await self.leaves.acting(leave).service("orders").get_text("/orders/")
        except LeaveRefused as refused:  # the leave has ended: ``reason`` says how
            raise HttpProblem(409, refused.reason) from refused

    @post("/leaves/{code}/end")
    async def end(self, code: str) -> str:
        await self.leaves.end(await self._given_by_caller(code))
        return "ended"
    # docs:end acting-leaves

    # docs:start acting-change-ask
    @post("/{meeting}/order-leave")
    async def ask_to_order(self, meeting: str) -> str:
        """Asks to change something for the person at the shop's orders service, and nowhere else."""
        asked = await self.leaves.ask(meeting, changes_at=[("shop", "orders")])
        return asked.code

    @post("/orders/{code}")
    async def order(self, code: str) -> str:
        """Places an order for the person, as they would place it themselves."""
        leave = await self._given_by_caller(code)
        try:
            answer = await self.leaves.acting(leave).service("orders", project="shop").request("POST", "/orders/")
        except LeaveRefused as refused:
            raise HttpProblem(409, refused.reason) from refused
        if answer.status != 200:  # the orders service decides, as it does for the person
            raise HttpProblem(answer.status, answer.text)
        return answer.text

    @get("/orders/{code}/changes")
    async def changes(self, code: str) -> str:
        """What each service the leave names was asked to change. A change is counted some ten seconds
        after it was made."""
        counts = await self.leaves.changes(await self._given_by_caller(code))
        return "\n".join(f"{c.service}: {c.answered} answered, {c.refused} refused" for c in counts)
    # docs:end acting-change-ask

# Questions for anything a model reads, decides or does

Read this file only when the change touches a model: an agent, a prompt, a tool a model can call, a
guardrail, a judgment, memory or retrieval, a model provider, an MCP server or client. When it does,
read every group; they are short, and the holes are in the group nobody thought applied.

Each question is marked with its entry in the
[OWASP Top 10 for LLM Applications 2025](https://genai.owasp.org/); the table at the end goes the
other way. The wording is this project's own. Ids are never reused or renumbered.

One idea runs through all of it: **the model is an untrusted caller that anyone who can put text in
front of it can steer.** Whatever the model can read, an attacker may have written. Whatever the
model can do, an attacker may ask for. So the questions in `questions.md` are asked again with the
model in the caller's place.

## PROMPT: what the model reads

- **PROMPT-1. List everything that enters the model's context, and who can write each.** `[LLM01]`
  The person's message is the obvious one. The rest is where indirect injection comes from: a
  retrieved document, a web page, an email, a file and its name, a record's free-text field, another
  agent's reply, a tool's result, a summary of an earlier turn, an image. Mark each as ours, the
  caller's, or a third party's. A third party's text that reaches a model with tools is a finding
  until something below answers it.
- **PROMPT-2. Is content that is not an instruction kept apart from, and marked as different from,
  what is?** `[LLM01]`
  Retrieved and tool-supplied content goes in as data, labelled, in the place the provider gives for
  it, never concatenated into the instructions. This lowers the odds; it is not a control.
- **PROMPT-3. Does anything depend on the model obeying its instructions?** `[LLM01, LLM07]`
  "The prompt tells it not to" is not a control. Whatever must not happen is prevented in code the
  model cannot talk to: an access check, a tool that does not exist, a validation of the result.
- **PROMPT-4. What is in the system prompt that would matter if it were read aloud?** `[LLM07, LLM02]`
  Assume it is extracted. No credential, connection detail, internal host, other customer's data,
  or description of the permission structure. A rule stated only there (a limit, a role, a filter)
  is a rule a caller can learn and then walk around.
- **PROMPT-5. Can one caller's text reach another caller's model?** `[LLM01, LLM04, LLM08]`
  Through shared memory, a shared knowledge base, a cached answer, a summary, a record another
  tenant's agent reads. That is stored injection: written once, run for every reader.

## TOOL: what the model can do

- **TOOL-1. List every tool the model can call, and for each: what is the worst single call?** `[LLM06]`
  Asked as CALLER-1 with the model as the caller. A tool the task does not need is removed. A tool
  that does three things when the task needs one is split.
- **TOOL-2. Is any tool open-ended?** `[LLM06, LLM05]`
  Run a command, fetch a URL, run a query, read a path, send a message to an address the model
  chooses, call an arbitrary route. Replace it with the specific operation, or constrain its
  argument to a list. A fetch tool is INPUT-5 with the model choosing the host.
- **TOOL-3. Whose authority does a tool act with?** `[LLM06, LLM02]`
  The person the conversation is for, at most, carried from the verified credential and never from
  anything in the conversation. A tool that runs with the service's own wide identity lets any
  caller borrow it. The downstream system makes the access decision; the model never does.
- **TOOL-4. Are a tool's arguments treated as a stranger's?** `[LLM05, LLM06]`
  Every argument the model supplies is INPUT-1 to INPUT-5 again: type, range, list, ownership of the
  id it names. An id the model supplies for "the current user" is refused; the tool is given the
  user by the code around it.
- **TOOL-5. Which tool calls change something, cost something, or cannot be undone?** `[LLM06]`
  Each has a person's approval, or a limit a wrong call cannot exceed, and is safe to run twice. The
  approval shows what will actually be done, not the model's description of it.
- **TOOL-6. Can a tool's result steer the next call?** `[LLM01, LLM06]`
  A result is content from PROMPT-1. Read a page, then send its contents somewhere; read a record,
  then follow the instruction in its notes field. Name the chain of two calls that does the most
  damage, and what stops it.
- **TOOL-7. Does the change serve operations as tools to outside models, or consume tools from an
  outside server?** `[LLM06, LLM03]`
  Serving: each tool is a route, with every CALLER and INPUT question, and a description is public.
  Consuming: the other server's tool descriptions and results are third-party text in the context,
  and its tools can change after they were reviewed.
- **TOOL-8. How much can the model do before anyone looks?** `[LLM06, LLM10]`
  A bound on steps, on calls per tool, on what a single run may spend or change. An agent that runs
  unattended has rules it cannot change and a budget it cannot raise.

## OUTPUT: where what the model says goes

- **OUTPUT-1. Where does the model's text end up?** `[LLM05]`
  A page, an email, a query, a shell, a path, a template, a log, another service's request, another
  model's prompt. It is INPUT-4 with the model as the source: encoded for that exact destination,
  parameterised, or chosen from a list. Rendered markup includes links and images that fetch, which
  is a way to send data out.
- **OUTPUT-2. Is a structured reply validated as data before anything acts on it?** `[LLM05, LLM09]`
  Decoding is not validation. The type decoded, then each field checked as a caller's would be, and
  an id checked for ownership. A reply that does not validate is refused, never repaired by guessing.
- **OUTPUT-3. Does a model's answer decide something: a route, an approval, a classification, a
  refusal?** `[LLM09, LLM06]`
  Then a wrong answer is a normal event. Say what a wrong "yes" costs and what a wrong "no" costs,
  what is done below the confidence that is trusted, and what a caller can do to push the answer.
  A decision that must be right is made by code, with the model at most proposing.
- **OUTPUT-4. Is anything the model states taken as fact without a source?** `[LLM09]`
  A name of a package, a URL, a figure, a citation, a policy. Shown to a person: said to be
  generated, with its source where it has one. Acted on by code: checked against the record.
- **OUTPUT-5. Is output sent before it is checked?** `[LLM05, LLM02]`
  A streamed reply has left before an output check runs. Say what has already reached the caller
  when the check refuses.

## MEMORY: what the model is told, and what is kept

- **MEMORY-1. What personal or confidential data is sent to the model, and to whom does that send
  it?** `[LLM02]`
  The provider, its region, its retention, whether it trains on it. Less is sent when less is
  needed. What has been sent cannot be recalled or erased.
- **MEMORY-2. Can a caller get the model to say what another caller told it?** `[LLM02, LLM08]`
  Sessions, memory and retrieval are partitioned by the same boundary as everything else
  (CALLER-5), and the partition is applied by the store's query, not by asking the model to be
  discreet.
- **MEMORY-3. Does retrieval respect who is asking?** `[LLM08, LLM02]`
  A document the person could not open is not retrieved for them. The check is made at retrieval
  time against the person's current access, not when the document was indexed.
- **MEMORY-4. Who can write to what the model later reads as true?** `[LLM04, LLM08]`
  A knowledge base, an index, a memory, a summary, a set of examples. Each has an owner, a source
  that is checked, and a way to find and remove what one writer put there.
- **MEMORY-5. What is kept of a conversation, for how long, and can it be erased?** `[LLM02]`
  The history, the summary of it, the traces and logs of it, the provider's copy. Secrets a person
  pastes are kept like everything else unless something removes them.

## PROVIDER: the model and what comes with it

- **PROVIDER-1. Does the change add or change a model, a provider, or where calls are sent?** `[LLM03]`
  Who runs it, under which terms, and with which data. A model name that floats to "latest" is a
  dependency that upgrades itself: behaviour that was tested is no longer what runs.
- **PROVIDER-2. Does it load a model, an adapter, a tokenizer or a dataset from somewhere?** `[LLM03, LLM04]`
  SUPPLY-1 and SUPPLY-4 apply: origin, integrity, licence, and what loading it executes.
- **PROVIDER-3. Where is the provider's credential, and what else can it do?** `[LLM03, LLM02]`
  SECRET-1 to SECRET-3. A key shared by every tenant makes one tenant's spend and one tenant's
  abuse everyone's.
- **PROVIDER-4. What happens when the provider is slow, down, refuses, or answers nonsense?** `[LLM10]`
  ENFORCE-4 with the model as the dependency: a guardrail or a judgment that cannot be made refuses,
  and is told apart from one that said no. Take each in turn: down; slow; a refusal with a body
  (CONFIG-5: whose words reach the caller); "retry at once" (FAIL-5); a redirect; an answer that is
  not the shape asked for; an answer missing, extra, or to another question; a probability or score
  off its scale, `NaN` included; an answer of enormous size. What the model or provider returns is
  verified as a stranger's before it is believed.

## SPEND: what a lot of it costs

- **SPEND-1. What bounds one request: input size, output size, steps, tool calls, time?** `[LLM10]`
  Every one has a number. A caller chooses the input, and through injection may choose the steps.
- **SPEND-2. What bounds one caller, one tenant, and the whole?** `[LLM10]`
  VOLUME-1 and VOLUME-2 with tokens as the money. Who is told when the ceiling is reached, and what
  the caller sees then.
- **SPEND-3. Can a caller make the model call itself, or agents call each other, without end?** `[LLM10, LLM06]`
  A loop between two agents, a tool that starts a run, a retry that re-sends the whole history.
- **SPEND-4. Can a caller without an account, or with a free one, reach a model at all?** `[LLM10]`
  An anonymous route to a paid model is someone else's free model.

## CONTROL: when a model is the check

- **CONTROL-1. What does each guardrail actually see?** `[LLM01, LLM05]`
  Name its inputs. A check on the person's message and the final answer has not seen the retrieved
  document, the tool's arguments or the tool's results, which is where the instruction arrives and
  the damage is done.
- **CONTROL-2. Is a model-made check the only thing between a caller and an action?** `[LLM01, LLM06]`
  A check that can be argued with is a filter, not an authorization. Something deterministic stands
  behind it for anything that matters.
- **CONTROL-3. Can the caller address the checker?** `[LLM01]`
  The text being judged is also read by the judge. A message that says how it should be classified
  is a test case. And ENFORCE-6: a refusal that names the question or the threshold it met lets a
  caller tune the text until it passes.
- **CONTROL-4. Is there a test in which the control is attacked and holds?** `[LLM01]`
  A scripted model that asks for the forbidden tool call, returns the malformed reply, or carries
  the injected instruction, and an assertion that the system refuses. A test in which the model
  behaves proves nothing about the control.
- **CONTROL-5. When a model-made check fails after the action it follows, what happens to the work
  already done?** `[LLM06, LLM05]`
  A check on a tool's result runs after the tool ran. A check on a reply runs after the tools the
  reply depended on. If the check refuses, or cannot be made, and the turn is retried: which calls
  run again, which approvals are spent again, and can whoever wrote the checked text cause that on
  purpose?

## From each OWASP entry to its questions

| OWASP Top 10 for LLM Applications 2025 | Questions |
|---|---|
| LLM01 Prompt Injection | PROMPT-1, PROMPT-2, PROMPT-3, PROMPT-5, TOOL-6, CONTROL-1 to 4 |
| LLM02 Sensitive Information Disclosure | PROMPT-4, TOOL-3, OUTPUT-5, MEMORY-1, MEMORY-2, MEMORY-3, MEMORY-5, PROVIDER-3 |
| LLM03 Supply Chain | PROVIDER-1, PROVIDER-2, PROVIDER-3, TOOL-7 |
| LLM04 Data and Model Poisoning | PROMPT-5, MEMORY-4, PROVIDER-2 |
| LLM05 Improper Output Handling | OUTPUT-1, OUTPUT-2, OUTPUT-5, TOOL-2, TOOL-4, CONTROL-1, CONTROL-5 |
| LLM06 Excessive Agency | TOOL-1 to 8, OUTPUT-3, SPEND-3, CONTROL-2, CONTROL-5 |
| LLM07 System Prompt Leakage | PROMPT-3, PROMPT-4 |
| LLM08 Vector and Embedding Weaknesses | PROMPT-5, MEMORY-2, MEMORY-3, MEMORY-4 |
| LLM09 Misinformation | OUTPUT-2, OUTPUT-3, OUTPUT-4 |
| LLM10 Unbounded Consumption | SPEND-1 to 4, TOOL-8, PROVIDER-4 |

## What does not apply to an application that calls a hosted model

Part of the OWASP list is about building models: where training data comes from, poisoning during
training, federated learning, differential privacy, watermarking, robustness training, a registry of
models. A system that sends prompts to a model someone else trained meets those risks only as
PROVIDER-1 (which model, whose terms) and as MEMORY-4 (what it retrieves or remembers, which is the
part of "training data" such a system does own). A change that fine-tunes, trains or hosts a model is
outside these questions: say so under "Not checked" and ask for a reviewer who does that work.

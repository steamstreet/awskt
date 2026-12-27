# Agent skills for awskt

Skills that teach a coding agent to build event-driven applications on DynamoDB with awskt, as native
Kotlin Lambdas. They follow the open [Agent Skills](https://agentskills.io) format, so they work in
Claude Code, Codex, Cursor and other tools that read `SKILL.md`.

| Skill | Covers |
|---|---|
| [awskt-service](skills/awskt-service/SKILL.md) | Architecture, modules, Gradle, packaging and deployment of a native Lambda |
| [awskt-dynamodb](skills/awskt-dynamodb/SKILL.md) | Items, queries, conditions, transactions and entities with `dynamokt` |
| [awskt-events](skills/awskt-events/SKILL.md) | Event schemas, publishing, and EventBridge handlers |
| [awskt-handlers](skills/awskt-handlers/SKILL.md) | HTTP, DynamoDB stream and SQS handlers, retries and idempotency |
| [awskt-aws-clients](skills/awskt-aws-clients/SKILL.md) | S3, SQS, Scheduler, Bedrock and the other clients, credentials, batches |
| [awskt-testing](skills/awskt-testing/SKILL.md) | Testing all of the above without deploying |

## Install

In Claude Code:

```
/plugin marketplace add steamstreet/awskt
/plugin install awskt@awskt
```

In any supported agent, from the root of your project:

```bash
npx skills add steamstreet/awskt
```

Or copy the directories under `skills/` into your project's `.claude/skills/` or `.agents/skills/`.

## Changing a skill

The Kotlin examples are compiled, and the tests among them are run, by the `agent-skills-check` module:

```bash
./gradlew :agent-skills-check:check
```

The words after `kotlin` on a code fence say which source set the example belongs to, such as
`commonMain`, `nativeMain` or `commonTest`. Examples in one Markdown file share a package, so a later
one can use an earlier one. Each needs its own imports. A fence that names a file, such as
`build.gradle.kts`, is not compiled.

`SkillClaimsTest` in that module pins the behavior that the skills warn about. When a fix in awskt
makes one of those tests fail, update the skill along with it.

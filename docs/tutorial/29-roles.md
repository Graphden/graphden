# Lesson 29 — Roles: capabilities as a bundle

**Goal**: define a role once, hand it to several people, and change
what all of them can do by editing one row.

**Concepts**: org-management capabilities, `:role`, role membership,
the Roles panel, why a role is not a namespace grant.

> Prefer to be shown? This lesson exists as a guided in-editor tour —
> pick “Interactive tutorial” in the account menu. It needs an
> organization and the `manage-roles` capability; without them the
> catalogue lists it, disabled, with the reason on the row.

## The axis this lives on

Lesson 28 drew the line and this lesson picks up the other side of it.
There are **two independent axes** of permission:

| | **Namespace grants** (Lesson 28) | **Org-management capabilities** |
|---|---|---|
| Answer | may this person touch `acme.billing`? | may this person administer the org? |
| Values | `read`, `write`, `execute`, `admin`, `bind-args`, `append-list`, `view-impl` | `manage-users`, `manage-grants`, `manage-roles`, `manage-apps`, `publish-packages` |
| Scope | one namespace subtree | the whole org |
| Bundled by | — | **a role** |

`admin` on a namespace does NOT imply `manage-users`. Ownership of the
org implies all of the management capabilities, implicitly — that is
what makes the owner the owner.

A **role** is a named bundle on the second axis: `{name, capabilities,
members}`. Nothing more. It exists so you can say "these three people
run the org's membership" once, instead of issuing the same capability
to three people and remembering all three when it changes.

## The panel

Account menu → **Organization** → **Roles** (gated on `manage-roles`,
so an org owner always sees it). One row per role:

```text
support     manage-users, manage-grants     alice, bob     ×
```

- **name** — yours to choose; it means nothing to the system.
- **capabilities** — from the fixed five above. The create form is a
  set of checkboxes, not a free-text field, because these five are the
  entire vocabulary.
- **members** — an editable, comma-separated list of **usernames**. A
  member's username is the sign-in email of their account — the same
  string the Members panel lists them under (lesson 27). It is
  a **set**, not an append: submitting the field replaces the whole
  membership, so removing a name from the box removes that person from
  the role.
- **×** — delete the role. The members keep their accounts and their
  namespace grants; only what the role conferred goes away.

## Why bundle at all

Because the alternative rots. Issue `manage-users` to three people
individually and the org's answer to "who can invite members?" is
spread across three rows that nothing ties together. Six months later,
tightening the policy means finding all three.

With a role, the answer is one row, and changing it changes everyone's
effective capabilities at once — the next request each of them makes
already reflects it. This is the same argument lesson 03 makes about
`parent-ids` and lesson 32 makes about packages: name the shared thing
once, and let the places that need it point at the name.

## What a role does not do

- **It does not grant namespace access by itself.** A `support` role
  with `manage-users` lets alice invite people; it does not let her
  read `acme.billing`. That is a grant (Lesson 28), and it stays
  separate on purpose — administering an org and reading its code are
  different powers, and plenty of people should have exactly one of
  them. A role can, however, be the *subject* of such a grant: type
  the role's name in the grants form and every member holds that
  namespace grant — the team is the unit, membership is edited here.
- **It does not nest.** A role holds capabilities, not other roles.
- **It is org-scoped.** A role in `acme` means nothing in `globex`,
  even for the same account (lesson 33).

## Reading the effective answer

A member's effective org capabilities are the union of:

- everything their roles confer, plus
- any capability granted to them directly, plus
- **all** of them if they own the org.

The editor reads that union out of the capabilities header on every
response, which is why a panel the reader may not use is simply not
rendered — the Members panel is absent without `manage-users`, the
Roles panel without `manage-roles`. Nothing is hidden that would
otherwise work; the affordance and the permission are the same fact.

## Try it

Use a separate training organization you own on a tenancy-enabled
instance. Roles apply across branches. Keep real users and data out of it.

1. Open **Organization** → **Roles** from the account menu.
2. Choose an unused name such as `tutorial-support`, select only
   `manage-users` and click **+ Add role**. Verify that your new role
   has an empty member list.
3. In that role's member field, enter your own sign-in email and click
   **Save**. Check the saved address. Saving replaces the entire list.
4. The owner already has access to **Members**. A member who lacked
   `manage-users` would gain that permission through this role.
5. Check that only your own email appears in this role. Clear the
   member field and click **Save**. Confirm that the role is still
   listed with no members.
6. Delete just this empty practice role with **×**. Your organization
   membership and owner permissions remain unchanged.

## Where this shows up next

- **Members** (lesson 27) — who is in the org at all; a role only
  matters for someone already in it.
- **Grants** (Lesson 28) — the other axis, per namespace.
- **Across organizations** (lesson 33) — roles do not travel; each org
  answers for itself.

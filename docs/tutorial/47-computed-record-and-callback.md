# 47. Build a record and supply a callback

## Goal

Bind a function that produces a profile record and a callback that formats
the greeting. Run with one builder input and one renderer input. The
editor offers this lesson when your deployment supports structured-input-run
and can authorize the template and both package functions.

## Try it

1. Open **Build a record and supply a callback** from the editor on **main**.
   Select `lesson-compute.structured/lesson-computed-greeting`.
2. Choose **Extend**. Name the sample `tutorial-computed-greeting`, keep
   the root namespace selected and click **Save**.
3. Under **Remaining inputs**, expand **style** and click **Bind** beside
   **callback**. Click **Choose function**, search for `decorate-greeting-input`
   and select `lesson-compute.callback/decorate-greeting-input`. Confirm
   **Bind**. Its mark remains an input for each run.
4. Open **Structured inputs**. Click **Bind** next to **profile**, choose
   **Choose function**, select `lesson-compute.builder/build-greeting-profile`
   and confirm. This binding computes the whole record. Its own **name**
   input is still free.
5. Open **Run**. In the builder’s profile group, enter `Ada` for **name**.
   Enter `team` for the style’s **suffix** and `!` for the callback’s
   **mark**. Click **Run**.

   ```text
   Hello Ada! · team
   ```

6. Keep the name and suffix. Change **mark** to `?` and run again.
   The new result is `Hello Ada? · team`.
7. Click **Finish** and choose cleanup to delete the lesson branch.

The builder adds “Hello” and a space to the name. The renderer passes
that greeting to the callback as its `string` argument, so only **mark**
appears in the callback’s part of the Run form. The **suffix**
you supply goes directly to the renderer.

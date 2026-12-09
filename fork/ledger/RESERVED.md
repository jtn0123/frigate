# Reserved audit IDs

Open audit item IDs reserved so unrelated ledger rows do not claim them (I174).
When implementing a reserved item, remove its row from this table in the same
commit that adds `fork/ledger/<ID>.md`. IDs that already have a row in `FORK.md`
(such as ongoing multi-wave item `I3`) are already claimed there and are not
listed here.

| ID | Summary |
|----|---------|
| A11 | Split session handling out of AppViewModel |
| A12 | Break the package import cycles |
| A13 | Load screen data one way |
| A14 | Tidy loose scopes and global UI state |
| A16 | Run outage detection and recovery once per session, not per screen |
| A17 | Take the Timeline's window stitching out of the screen code |
| B55 | Use server time for the remaining request windows |
| B56 | Add response models to the JSON routes the app and web UI call |
| B66 | Log failures in the review description threads |
| B70 | Send a readable message with the login rate limit |
| B71 | Keep the reviewed mark on reviews opened one at a time |
| B73 | Keep export chapter titles on the real first frame after the keyframe fix |
| C41 | Give screens plain inputs instead of the whole view model |
| C42 | Lay out Review and Settings for tablets and unfolded phones |
| C43 | Finish the inbox store: batch writes and fix the thumbnail fallback |
| C44 | Keep lowering the web's unsafe-type baseline |
| C45 | Read the live grid selection off the main thread |
| C46 | Add content types to mixed lazy lists |
| C47 | Move the login placeholder into string resources |
| C49 | Keep Search, the tunnel log and landscape video controls clear of the system bars |
| D91 | Use fixed times in review test fixtures |
| D100 | Share the outage test helpers instead of copying them |
| D101 | Unit-test the small Timeline and outage decisions, and stop double Retry |
| D102 | Test the keyframe fix against the real video server |
| E58 | Build releases only from this fork's caches |
| E59 | Check the remaining downloads in the image build |
| E60 | Do not share the home folder with the release VM |
| E62 | Drop system picker results that arrive while the app is locked |
| F26 | Script the verification-metadata update |
| F34 | Replace the frozen Material icons library with the icons the app uses |
| F35 | Move detekt off the alpha, or record why it is needed |
| G26 | Stop the live dot from redrawing every frame |
| G27 | Add a baseline profile |
| G29 | Remember the network check on plain-HTTP sessions |
| G31 | Keep network signal changes from redrawing the app root |
| G32 | Read Saved Clips' next page only when it is wanted, and only while showing |
| G34 | Pause the player's position timer in the background |
| H14 | Document the app's missing features and packages |
| H16 | State the supported Android versions and SDK setup |
| H17 | Retire the stale grade reports |
| H19 | Correct the root README's upstream version and image list |
| I165 | Reduce the dependence on one laptop |
| I169 | Keep the dormant workflows from drifting |
| I171 | Record build and test durations |
| I185 | Lint the app's release script tests with Ruff |
| I187 | Pin the QEMU fallback to Colima and probe under the Docker lock |
| I188 | Show the real error when a release step fails |

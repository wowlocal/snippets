<p align="center">
  <img src="docs/images/readme-hero.png" alt="Snippets — Everything you need. Right at hand. Links, passwords, notes, and API tokens." width="100%">
</p>

<p align="center">
  A personal library of links, passwords, API tokens and notes,<br>
  ready for you and your agents.
</p>

<p align="center">
  <a href="https://github.com/wowlocal/snippets/releases/latest"><img src="docs/images/button-mac.svg" height="44" alt="Download for Mac"></a>&nbsp;
  <a href="https://apps.apple.com/app/id6799721490"><img src="docs/images/button-ios.svg" height="44" alt="iPhone and iPad on the App Store"></a>&nbsp;
  <a href="https://github.com/wowlocal/snippets/releases?q=%22Snippets+for+Android%22&amp;expanded=true"><img src="docs/images/button-android.svg" height="44" alt="Download for Android"></a>
</p>

<br>

<p align="center">
  <img src="docs/images/devices.png" width="100%" alt="The same fictional library in Snippets on a Mac, an iPhone and an Android phone">
</p>

## Type a keyword, get the text

Save something once and give it a keyword. On Mac, type `\meet` in any supported app and the
saved link takes its place. Press `⌘\` to search the whole library instead.

<p align="center">
  <img src="docs/images/keyword.png" width="100%" alt="Typing backslash me shows two suggestions; choosing Meeting room puts the saved link into the message">
</p>

## Keep secrets secret

Mark an entry **Secure** and its text moves into an encrypted vault. It opens with Touch ID,
Face ID, a fingerprint or your device password, and never expands by accident. The name, keyword
and tags stay readable so you can find the entry; keep the secret itself in the text.

## Let agents ask

Scripts and AI agents use the same library through `snippets-cli`. Ordinary entries are theirs
to read; for a secret, the Mac app asks you first.

```sh
snippets-cli search "dashboard"
snippets-cli reveal atlas-token     # waits for your approval
snippets-cli skill install          # teaches your agent the rest
```

## Take it with you

Everything works offline and without an account. To share one library between devices, turn on
end-to-end encrypted iCloud sync or use [a Git repository you own](docs/git-sync.md). An Android
phone joins your iCloud library with [a one-time code](docs/guide.md#link-an-icloud-library).

## Get Snippets

| | Requires | |
|---|---|---|
| **Mac** | macOS 14; iCloud sync needs macOS 15 | [Download](https://github.com/wowlocal/snippets/releases/latest) |
| **iPhone and iPad** | iOS or iPadOS 26 | [App Store](https://apps.apple.com/app/id6799721490) |
| **Android** | Android 9 | [Download the APK](https://github.com/wowlocal/snippets/releases?q=%22Snippets+for+Android%22&expanded=true) |
| **Linux** | Omarchy; GNOME as a preview | [In development](snippets-linux/README.md) |

## Learn more

- [Guide](docs/guide.md): every feature, shortcut and placeholder
- [Command line and agents](docs/cli.md)
- [Privacy policy](docs/privacy-policy.md) and [where your data lives](docs/guide.md#privacy-you-can-inspect)
- [Build and contribute](docs/development.md)

Free and open source under the [MIT License](LICENSE).

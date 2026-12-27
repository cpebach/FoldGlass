# 仕組み

## 構成

| 部品 | 動く場所 | 役割 |
|---|---|---|
| `MainActivity` | アプリ | 準備状況の表示と開始ボタン |
| `GlassService` | アプリ | グラスへの描画、カーソル、画面の付け外しの検知 |
| `TouchpadActivity` | アプリ（カバー画面） | タッチ操作を補助プロセスへ送る |
| `HomeActivity` | アプリ（仮想画面） | アプリ一覧 |
| `ServerProvider` | アプリ | 補助プロセスとの接続口。shellユーザーからの呼び出しだけを受け付ける |
| `Server` | 補助プロセス（shell権限） | 仮想画面の作成、アプリの起動、タッチの注入 |

```
カバー画面のタッチ → TouchpadActivity → GlassService → Server → 仮想画面へ注入
仮想画面の映像     → GlassService の SurfaceView（グラス上の重ね表示）→ グラス
```

`Server` は `app_process` で起動します。他のアプリを仮想画面で動かすことと、タッチの注入には、通常のアプリにない権限が必要なためです。呼び出し元のuidを毎回確認し、FoldGlass以外からの操作は拒否します。

## 端末の挙動と対応

SCG23（Android 16 / One UI 8.5）で確認した内容です。

| 挙動 | 対応 |
|---|---|
| 外部ディスプレイはミラー専用（`canHostTasks false`）で、アプリを直接起動できない | 仮想画面を作り、その映像をグラスへ重ねて描く |
| `FLAG_NOT_TOUCHABLE` 付きの重ね表示は不透明度が80%に制限され、暗くなる | このフラグを付けない |
| `ActivityThread` の `mConfigurationController` が空だと、Samsungの独自処理で落ちる | 起動時に設定する |
| カバー画面の使用中は、起動先がカバー画面へ書き換えられることがある | 起動の前後でタスクの表示先を確かめ、`moveRootTaskToDisplay` で移す |
| `OPENED` → `CLOSED` でスリープし、約0.5秒でロックされる。画面維持の指定や `fold_lock_behavior_setting` は効かない | ヒンジ角度で閉じ始めを検知し、先に `TENT` 状態を要求する。`TENT` → `CLOSED` ではスリープしない |
| カバー画面のウィンドウがフォーカスを取ると、グラス側のキーボードが切り離される（`invalid display ID`） | タッチパッドに `FLAG_NOT_FOCUSABLE` を付ける |
| USBの標準動作がMTPだと、画面ロック時にadbdが再起動する。補助プロセスはadbdと同じcgroupにいる | 標準動作を「充電のみ」にする |

仮想画面には「常にロック解除」のフラグを付けていません。スマホがロックされている間は、グラス側も操作できません。

## ログの見方

```powershell
adb logcat -s FoldGlass:V FoldGlassServer:V
```

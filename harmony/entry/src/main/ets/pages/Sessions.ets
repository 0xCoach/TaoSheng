/**
 * 会话记录页：列出 <filesDir>/sessions 下的会话，点一条回放 wav。
 * 数据来源：meta.json（时长/档位）+ segments.jsonl（段数与首段文本）。
 */
import { fileIo } from '@kit.CoreFileKit';
import { common } from '@kit.AbilityKit';
import { BusinessError } from '@kit.BasicServicesKit';
import { hilog } from '@kit.PerformanceAnalysisKit';
import { Player } from '../core/Player';
import { AppColors, AppHeader, AppMetrics, EmptyState, StatusPill } from '../common/AppUi';
import { Nav } from '../common/Nav';

function log(k: string, v: string | number): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, `${v}`);
}

interface SessionMeta {
  startedAt: number;
  endedAt: number;
  seconds: number;
  samples: number;
  tier: number;
  threads: number;
}

class SessionItem {
  name: string = '';
  dir: string = '';
  wavPath: string = '';
  seconds: number = 0;
  segCount: number = 0;
  firstText: string = '';
  tier: number = 0;
}

function fmtDur(sec: number): string {
  const m: number = Math.floor(sec / 60);
  const s: number = Math.floor(sec % 60);
  return `${m}:${s < 10 ? '0' : ''}${s}`;
}

function fmtName(name: string): string {
  // 20261209-224620 → 12-09 22:46:20
  if (name.length !== 15) {
    return name;
  }
  return `${name.substring(4, 6)}-${name.substring(6, 8)} ${name.substring(9, 11)}:${name.substring(11, 13)}:${name.substring(13, 15)}`;
}

@Entry
@Component
struct SessionsPage {
  @State items: SessionItem[] = [];
  @State playingName: string = '';
  @State speed: number = Player.speed;
  @State msg: string = '';

  aboutToAppear(): void {
    this.speed = Player.speed;
    this.reload();
  }

  aboutToDisappear(): void {
    this.stopPlayback();
  }

  private reload(): void {
    const list: SessionItem[] = [];
    try {
      const ctx = getContext() as common.UIAbilityContext;
      const root: string = `${ctx.filesDir}/sessions`;
      if (!fileIo.accessSync(root)) {
        this.items = [];
        this.msg = '还没有会话';
        return;
      }
      const names: string[] = fileIo.listFileSync(root);
      names.sort();
      names.reverse();
      for (let i = 0; i < names.length; i++) {
        const item: SessionItem = this.readOne(`${root}/${names[i]}`, names[i]);
        if (item.wavPath !== '') {
          list.push(item);
        }
      }
      log('sessions_count', list.length);
    } catch (e) {
      const err = e as BusinessError;
      log('sessions_list_error', `${err.code}:${err.message}`);
      this.msg = `读取失败：${err.message}`;
    }
    this.items = list;
    if (list.length === 0) {
      this.msg = '还没有会话';
    } else {
      this.msg = `共 ${list.length} 条会话`;
    }
  }

  private readOne(dir: string, name: string): SessionItem {
    const item: SessionItem = new SessionItem();
    item.name = name;
    item.dir = dir;
    const wav: string = `${dir}/audio.wav`;
    if (fileIo.accessSync(wav)) {
      item.wavPath = wav;
    }
    try {
      const metaText: string = fileIo.readTextSync(`${dir}/meta.json`);
      const meta: SessionMeta = JSON.parse(metaText) as SessionMeta;
      item.seconds = meta.seconds;
      item.tier = meta.tier;
    } catch (e) {
      // meta 缺失不阻塞列表
      if (item.wavPath !== '') {
        const sz: number = fileIo.statSync(wav).size;
        item.seconds = sz > 44 ? (sz - 44) / 32000 : 0;
      }
    }
    try {
      const jsonl: string = fileIo.readTextSync(`${dir}/segments.jsonl`);
      const lines: string[] = jsonl.split('\n');
      for (let i = 0; i < lines.length; i++) {
        const line: string = lines[i].trim();
        if (line === '') {
          continue;
        }
        item.segCount += 1;
        if (item.firstText === '') {
          const obj: Record<string, string | number> = JSON.parse(line) as Record<string, string | number>;
          item.firstText = `${obj.t}`;
        }
      }
    } catch (e) {
      // 没分段也算正常（静音会话）
    }
    return item;
  }

  private async play(item: SessionItem): Promise<void> {
    await Player.stop();
    this.playingName = item.name;
    const ok: boolean = await Player.play({
      path: item.wavPath,
      onEnded: () => {
        this.playingName = '';
      },
      onNotice: (text: string) => {
        // 被来电/别的应用抢占、或拔了耳机：播放器已停，按钮必须跟着回到"可播"，
        // 否则界面还写着"播放中…"却在放空气。
        this.playingName = '';
        this.msg = text;
      },
    });
    if (!ok) {
      this.playingName = '';
      this.msg = '回放失败，这段录音可能已清理';
    }
    log('session_play', item.name);
  }

  private async stopPlayback(): Promise<void> {
    this.playingName = '';
    await Player.stop();
  }

  private cycleSpeed(): void {
    this.speed = Player.nextSpeed(this.speed);
    Player.setSpeed(this.speed);
    log('session_speed', this.speed);
  }

  onBackPress(): boolean {
    Nav.backOrHome();
    return true;
  }

  build() {
    Column({ space: 10 }) {
      AppHeader({
        title: '会话记录',
        subtitle: this.msg,
        back: true,
        actionText: `${this.speed}x`,
        onBack: () => {
          Nav.backOrHome();
        },
        onAction: () => {
          this.cycleSpeed();
        }
      })

      if (this.items.length === 0) {
        EmptyState({ title: '还没有会话', hint: '开始一次录音后，这里会按时间倒序列出。' })
      }
      List({ space: 8 }) {
        ForEach(this.items, (item: SessionItem) => {
          ListItem() {
            Column({ space: 5 }) {
              Row({ space: 8 }) {
                Text(fmtName(item.name)).fontSize(15).fontWeight(FontWeight.Medium).fontColor(AppColors.text)
                Text(fmtDur(item.seconds)).fontSize(11).fontColor(AppColors.sub)
                StatusPill({ label: `档位 ${item.tier}`, tone: 'neutral' })
                Blank()
                Text(this.playingName === item.name ? '播放中…' : `${item.segCount} 段`)
                  .fontSize(10).fontColor(this.playingName === item.name ? AppColors.success : AppColors.faint)
              }.width('100%')
              if (item.firstText !== '') {
                Text(item.firstText).fontSize(12).fontColor(AppColors.sub).maxLines(1)
                  .textOverflow({ overflow: TextOverflow.Ellipsis }).width('100%')
              }
            }
            .padding(13)
            .width('100%')
            .borderRadius(12)
            .backgroundColor(this.playingName === item.name ? AppColors.primarySoft : AppColors.card)
            .border({ width: 1, color: this.playingName === item.name ? AppColors.primary : AppColors.line })
            .onClick(() => {
              if (this.playingName === item.name) {
                this.stopPlayback();
              } else {
                this.play(item);
              }
            })
          }
        }, (item: SessionItem) => item.name)
      }
      .layoutWeight(1)
      .width('100%')
      .scrollBar(BarState.Auto)
    }
    .padding(AppMetrics.pagePadding)
    .width('100%')
    .height('100%')
    .backgroundColor(AppColors.bg)
  }
}


/**
 * 文件交付统一出口：分享面板 → 数据发送 → 另存为 → 路径进剪贴板。
 *
 * 夜间鼾声切片、事件整段导出、诊断包的交付都走这里，避免每个功能各自拼一套
 * “分享失败怎么办”。文案由调用方给，这里只负责把文件递出去。
 */
import { common, Want } from '@kit.AbilityKit';
import { fileIo, fileUri, picker } from '@kit.CoreFileKit';
import { pasteboard } from '@kit.BasicServicesKit';
import { systemShare } from '@kit.ShareKit';
import { hilog } from '@kit.PerformanceAnalysisKit';

function log(k: string, v: string): void {
  hilog.info(0x0001, 'TAOSHENG', '[TAOSHENG] %{public}s=%{public}s', k, v);
}

/** 一个待交付文件：标题用于分享面板，saveName 用于“另存为”的默认文件名。 */
export interface ShareFileOptions {
  title: string;
  /** ShareKit 的 UTD，音频 general.file 也可；文本用 general.plain-text。 */
  utd: string;
  /** 隐式 Want 依次尝试的 MIME。 */
  mimes: string[];
  saveName: string;
  /** 返回文案前缀，例如「已导出」。 */
  verb: string;
}

export class Deliver {
  private static async send(ctx: common.UIAbilityContext, uri: string, type: string): Promise<boolean> {
    const want: Want = {
      action: 'ohos.want.action.sendData',
      type: type,
      parameters: { 'ability.params.stream': [uri] },
    };
    try {
      await ctx.startAbility(want);
      return true;
    } catch (e) {
      log('deliver_want_error', `${type}:${e}`);
      return false;
    }
  }

  /**
   * 隐式 Want（sendData）在没装接收方的机器上必然报 “No matching ability”，
   * 所以先拉系统分享面板（微信/邮件/保存都在里面），再退到另存为。
   */
  static async shareFile(ctx: common.UIAbilityContext, path: string, opt: ShareFileOptions): Promise<string> {
    let uri: string = '';
    try {
      uri = fileUri.getUriFromPath(path);
    } catch (e) {
      log('deliver_uri_error', `${e}`);
    }
    if (uri !== '') {
      try {
        const data: systemShare.SharedData = new systemShare.SharedData({
          utd: opt.utd,
          uri: uri,
          title: opt.title,
        });
        const controller: systemShare.ShareController = new systemShare.ShareController(data);
        const options: systemShare.ShareControllerOptions = {
          selectionMode: systemShare.SelectionMode.SINGLE,
          previewMode: systemShare.SharePreviewMode.DETAIL,
        };
        await controller.show(ctx, options);
        return `${opt.verb}「${opt.title}」，已打开分享`;
      } catch (e) {
        log('deliver_sheet_error', `${e}`);
      }
    }
    if (uri !== '') {
      for (let i = 0; i < opt.mimes.length; i++) {
        const ok: boolean = await Deliver.send(ctx, uri, opt.mimes[i]);
        if (ok) {
          return `${opt.verb}「${opt.title}」，已调起分享`;
        }
      }
    }
    try {
      const saveOpt: picker.DocumentSaveOptions = new picker.DocumentSaveOptions();
      saveOpt.newFileNames = [opt.saveName];
      const p: picker.DocumentViewPicker = new picker.DocumentViewPicker(ctx);
      const uris: string[] = await p.save(saveOpt);
      if (uris.length > 0) {
        try {
          fileIo.copyFileSync(path, uris[0]);
          return `${opt.verb}「${opt.saveName}」到所选位置`;
        } catch (ce) {
          log('deliver_save_error', `${ce}`);
        }
      }
    } catch (e) {
      log('deliver_picker_error', `${e}`);
    }
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, path);
      await pasteboard.getSystemPasteboard().setData(data);
      return `${opt.verb}「${opt.title}」，分享不可用，路径已复制`;
    } catch (e) {
      return `${opt.verb}「${opt.title}」，路径：${path}`;
    }
  }

  /** 复制一段文本（环境信息、链接等），失败时返回 false。 */
  static async copyText(text: string): Promise<boolean> {
    try {
      const data: pasteboard.PasteData = pasteboard.createData(pasteboard.MIMETYPE_TEXT_PLAIN, text);
      await pasteboard.getSystemPasteboard().setData(data);
      return true;
    } catch (e) {
      log('deliver_copy_error', `${e}`);
      return false;
    }
  }
}

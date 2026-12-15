package com.adownloader.app.ui;

import com.adownloader.app.tasks.TaskManager;

/** Words for task and item states and error codes (codes never contain addresses). */
public final class TaskText {
  private TaskText() {}

  public static String batchState(String state) {
    switch (state) {
      case TaskManager.ACTIVE:
        return "진행 중";
      case TaskManager.PAUSED:
        return "일시정지";
      case TaskManager.NEEDS_DECISION:
        return "일부 실패 · 선택 필요";
      case TaskManager.HELD:
        return "병합 보류";
      case TaskManager.MERGING:
        return "병합 중";
      case TaskManager.MERGE_FAILED:
        return "병합 실패";
      case TaskManager.COMPLETED:
        return "완료";
      case TaskManager.COMPLETED_WITH_FAILURES:
        return "완료 · 일부 실패";
      case TaskManager.CANCELED:
        return "취소됨";
      default:
        return "실패";
    }
  }

  public static String mergeState(String state) {
    switch (state) {
      case TaskManager.QUEUED:
        return "병합 대기";
      case TaskManager.RUNNING:
        return "병합 중";
      case TaskManager.COMPLETED:
        return "완료";
      case TaskManager.CANCELED:
        return "취소됨";
      case TaskManager.INTERRUPTED:
        return "중단됨";
      default:
        return "실패";
    }
  }

  public static String itemState(String state) {
    switch (state) {
      case TaskManager.WAITING:
        return "페이지 확인 대기";
      case TaskManager.CHECKING:
        return "페이지 확인 중";
      case TaskManager.I_QUEUED:
        return "대기";
      case TaskManager.DOWNLOADING:
        return "다운로드 중";
      case TaskManager.I_PAUSED:
        return "일시정지";
      case TaskManager.DONE:
        return "완료";
      case TaskManager.BLOCKED:
        return "접근 거부·보호됨";
      case TaskManager.NO_MEDIA:
        return "영상 없음";
      case TaskManager.EXCLUDED:
        return "제외됨";
      case TaskManager.I_CANCELED:
        return "취소됨";
      default:
        return "실패";
    }
  }

  /** Item state words for a play-while-saving (save queue) item. */
  public static String captureItemState(String state) {
    switch (state) {
      case TaskManager.WAITING:
        return "저장 대기";
      case TaskManager.CHECKING:
        return "페이지 여는 중";
      case TaskManager.DOWNLOADING:
        return "재생 저장 중";
      default:
        return itemState(state);
    }
  }

  public static boolean activeTask(String state) {
    return TaskManager.ACTIVE.equals(state)
        || TaskManager.MERGING.equals(state)
        || TaskManager.QUEUED.equals(state)
        || TaskManager.RUNNING.equals(state);
  }

  public static boolean failedTask(String state) {
    return TaskManager.FAILED.equals(state)
        || TaskManager.MERGE_FAILED.equals(state)
        || TaskManager.NEEDS_DECISION.equals(state)
        || TaskManager.INTERRUPTED.equals(state)
        || TaskManager.COMPLETED_WITH_FAILURES.equals(state);
  }

  /** An item's or a task's error code in words. */
  public static String error(String code) {
    if (code == null || code.isEmpty()) return "";
    String status = code.contains("_HTTP_") ? " (HTTP " + code.substring(code.lastIndexOf('_') + 1) + ")" : "";
    if (code.startsWith("PAGE_BLOCKED")) return "서버가 페이지 접근을 거부했습니다" + status;
    if (code.startsWith("PAGE_NOT_FOUND")) return "페이지를 찾을 수 없습니다" + status;
    if (code.startsWith("PAGE_SERVER_ERROR")) return "서버 오류로 페이지를 열지 못했습니다" + status + " · 나중에 다시 시도";
    if (code.startsWith("PAGE_NETWORK")) return "페이지에 연결하지 못했습니다";
    if (code.startsWith("PAGE_INVALID_URL")) return "올바른 페이지 주소가 아닙니다";
    if (code.startsWith("CAPTURE_SKIPPED_"))
      return "플레이어가 받지 못하는 구간이 있어 약 " + code.substring(16) + "초를 건너뛰고 저장했습니다";
    switch (code) {
      case "NO_MEDIA_FOUND":
        return "페이지에서 영상을 찾지 못했습니다. 페이지를 열어 재생한 뒤 다시 시도해 보세요";
      case "PAGE_LOAD_TIMEOUT":
        return "페이지 로딩 시간이 초과되었습니다";
      case "MEDIA_PROTECTED":
      case "DRM":
      case "ENCRYPTION_UNSUPPORTED":
        return "암호화·DRM 보호 영상이라 다운로드하지 않습니다";
      case "MEDIA_AUTH":
      case "MEDIA_ACCESS_BLOCKED":
        return "서버가 영상 다운로드를 거부했습니다";
      case "DUPLICATE_MEDIA":
        return "다른 항목과 같은 영상이라 제외했습니다";
      case "DUPLICATE_CONTENT":
        return "받은 영상이 앞 번호 항목과 같은 영상이라 제외했습니다 (페이지의 다른 영상이 잡혔을 수 있습니다)";
      case "INTEGRITY_CHECK_FAILED":
        return "받은 파일의 무결성 검사에 실패했습니다";
      case "ENQUEUE_FAILED":
        return "다운로드 대기열에 넣지 못했습니다";
      case "JOB_REMOVED":
        return "다운로드 기록이 삭제되었습니다";
      case "EXPIRED_URL":
        return "영상 주소가 만료되었습니다";
      case "MERGE_NEEDS_TWO":
        return "병합할 영상이 2개 미만입니다";
      case "CAPTURE_NO_PLAYER":
        return "페이지에서 플레이어를 찾지 못했습니다. 페이지를 직접 열어 메뉴의 재생하며 저장을 써 보세요";
      case "CAPTURE_NO_DATA":
        return "플레이어가 영상 데이터를 받지 않았습니다. 페이지를 직접 열어 재생한 뒤 다시 시도해 보세요";
      case "CAPTURE_NOT_MSE":
        return "이 페이지의 플레이어는 재생 저장 방식으로 받을 수 없습니다";
      case "CAPTURE_STALLED":
        return "플레이어가 영상을 더 받지 않아, 페이지를 세 번 다시 열어 이어 받아도 진행되지 않아 중단했습니다. 다시 시도해 보세요";
      case "CAPTURE_BUSY":
        return "메뉴에서 시작한 재생 저장이 너무 오래 끝나지 않아 건너뛰었습니다";
      case "CAPTURE_BUILD_FAILED":
        return "받은 데이터로 파일을 만들지 못했습니다";
      case "CAPTURE_RAW_TRACK":
        return "합치기에 실패해 받은 영상 트랙만 저장했습니다";
      case "CAPTURE_INCOMPLETE":
        return "세 번 받아도 영상 일부 구간이 빠져 저장하지 않았습니다. 다시 시도해 보세요";
      case "CAPTURE_INTERRUPTED":
        return "앱이 종료되어 재생 저장이 중단되었습니다. 다시 시도할 수 있습니다";
      case "NO_SPACE":
        return "저장 공간이 부족합니다";
      case "PROCESS_ENDED":
      case "INTERRUPTED":
        return "앱이 종료되어 중단되었습니다. 원본은 그대로이며 다시 시작할 수 있습니다";
    }
    String merge = mergeCode(code);
    if (merge != null) return merge;
    return com.adownloader.app.jobs.JobNotifications.message(
        code, com.adownloader.app.jobs.DownloadJobStore.State.FAILED);
  }

  /** Merge failure and incompatibility codes in words; null when not a merge code. */
  public static String mergeCode(String code) {
    if (code.startsWith("SOURCE_UNREADABLE_")) return code.substring(18) + "번 영상을 읽을 수 없습니다";
    if (code.startsWith("HDR_DECODER_UNAVAILABLE_CLIPS_"))
      return code.substring(30).replace('_', ',')
          + "번 영상(HDR·10비트)을 이 기기에서 디코딩할 수 없어 병합하지 못했습니다. 그 영상을 빼고 병합해 주세요";
    if (code.startsWith("TRANSCODE_")) return "재인코딩 중 오류 (" + code.substring(10) + ")";
    if (code.startsWith("VERIFY_")) return "결과 파일 검증 실패 (" + code.substring(7) + ") · 결과를 저장하지 않았습니다";
    switch (code) {
      case "JOIN_NOT_POSSIBLE":
        return "단순 이어붙이기를 할 수 없습니다 (영상 코덱이나 음성 형식이 다르거나 화면 방향이 다름). 자동 또는 호환성 우선을 선택하세요";
      case "LOSSLESS_NOT_POSSIBLE":
        return "영상 규격이 달라 무손실 병합을 할 수 없습니다. 자동 또는 호환성 우선을 선택하세요";
      case "DRM_PROTECTED_INPUT":
        return "DRM 보호 영상은 병합하지 않습니다";
      case "NEED_TWO_OR_MORE":
        return "두 개 이상의 영상을 선택하세요";
      case "NO_VIDEO_TRACK":
        return "영상 트랙이 없는 파일이 있습니다";
      case "STORAGE_INSUFFICIENT":
        return "저장 공간이 부족해 시작하지 않았습니다";
      case "STORAGE_FULL":
      case "STORAGE_LOW_DURING_MERGE":
        return "저장 공간이 부족해 안전하게 중단했습니다";
      case "OUTPUT_CREATE_FAILED":
      case "OUTPUT_UNAVAILABLE":
        return "결과 파일을 만들지 못했습니다";
      case "PUBLISH_FAILED":
        return "결과 파일을 저장하지 못했습니다";
      case "MUXER_REJECTED_FORMAT":
        return "이 형식은 무손실로 담을 수 없습니다";
    }
    return null;
  }

  /** Why stream copy is not possible, in words. */
  public static String incompatibility(String code) {
    switch (code) {
      case "VIDEO_CODEC_DIFFERS":
        return "영상 코덱이 다름";
      case "VIDEO_CONFIG_DIFFERS":
        return "영상 인코딩 설정이 다름";
      case "RESOLUTION_DIFFERS":
        return "해상도가 다름";
      case "ROTATION_DIFFERS":
        return "화면 방향(회전)이 다름";
      case "AUDIO_PRESENCE_DIFFERS":
        return "오디오가 없는 영상이 섞여 있음";
      case "AUDIO_CODEC_DIFFERS":
        return "오디오 코덱이 다름";
      case "AUDIO_FORMAT_DIFFERS":
        return "오디오 샘플링·채널이 다름";
      case "AUDIO_CONFIG_DIFFERS":
        return "오디오 인코딩 설정이 다름";
      case "VIDEO_CODEC_NOT_MP4_COPYABLE":
        return "MP4로 그대로 담을 수 없는 영상 코덱";
      case "AUDIO_CODEC_NOT_MP4_COPYABLE":
        return "MP4로 그대로 담을 수 없는 오디오 코덱";
      case "AUDIO_VIDEO_LENGTH_DIFFERS":
        return "영상과 음성 길이 차이가 큼";
      case "AUDIO_VIDEO_START_DIFFERS":
        return "영상과 음성 시작 시점이 다름";
      case "TIMESTAMP_GAP":
        return "타임스탬프 끊김";
      case "FRAME_RATE_DIFFERS":
        return "프레임레이트가 다름";
      case "TIMESTAMPS_NORMALIZED":
        return "시작 타임스탬프 보정";
      case "JOIN_VIDEO_CODEC_UNSUPPORTED":
        return "단순 이어붙이기를 지원하지 않는 영상 코덱 (H.264·HEVC만 가능)";
      case "REENCODE_FOR_PLAYER_COMPATIBILITY":
        return "호환성을 위해 H.264/AAC로 변환";
      default:
        return code;
    }
  }
}

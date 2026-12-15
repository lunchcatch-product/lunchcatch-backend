package com.lunchcatch.campaign.poster.client;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/*
 * 포스터 배경 이미지를 만드는 일이다(#106). 구현은 둘이고 Codex 실행 설정(campaign.poster-generation.codex-command)이
 * 있으면 CodexPosterImageGenerator 가, 없으면 FakePosterImageGenerator 가 뜬다.
 * 실패와 시간 초과는 빈 값으로 돌려주고 부르는 쪽이 POSTER-032 로 끝낸다.
 */
public interface PosterImageGenerator {

    Optional<Path> generate(Path workDir, List<Path> foodPhotos, List<Path> venuePhotos, String prompt);
}

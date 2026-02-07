//package jsu.weizixuan.firstdream.module.knowpost.controller;
//
//
//import jakarta.validation.Valid;
//import jsu.weizixuan.firstdream.module.knowpost.pojo.request.DescriptionSuggestRequest;
//import jsu.weizixuan.firstdream.module.knowpost.pojo.vo.DescriptionSuggestResponse;
//import lombok.RequiredArgsConstructor;
//import org.springframework.http.MediaType;
//import org.springframework.web.bind.annotation.PostMapping;
//import org.springframework.web.bind.annotation.RequestBody;
//import org.springframework.web.bind.annotation.RequestMapping;
//import org.springframework.web.bind.annotation.RestController;
//
//@RestController
//@RequestMapping(path = "/api/v1/knowposts", produces = MediaType.APPLICATION_JSON_VALUE)
//@RequiredArgsConstructor
//public class KnowPostAiController {
//
//    private final KnowPostDescriptionService descriptionService;
//
//    /**
//     * 生成不超过 50 字的知文描述。
//     * 需要鉴权（默认策略），防止匿名滥用。
//     */
//    @PostMapping(path = "/description/suggest", consumes = MediaType.APPLICATION_JSON_VALUE)
//    public DescriptionSuggestResponse suggest(@Valid @RequestBody DescriptionSuggestRequest req) {
//        String desc = descriptionService.generateDescription(req.content());
//        return new DescriptionSuggestResponse(desc);
//    }
//}
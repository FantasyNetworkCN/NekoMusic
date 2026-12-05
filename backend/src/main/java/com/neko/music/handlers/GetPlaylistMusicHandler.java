package com.neko.music.handlers;

import com.neko.music.i18n.ApiMessages;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.neko.music.Main;
import com.neko.music.service.PlaylistService;
import com.neko.music.service.UserAuthService;
import com.neko.music.util.PermissionHelper;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;

@WebServlet("/api/user/playlist/music/*")
public class GetPlaylistMusicHandler extends ApiServlet {
    private static final Logger logger = LoggerFactory.getLogger(GetPlaylistMusicHandler.class);
    private PlaylistService playlistService;
    private UserAuthService userAuthService;

    @Override
    public void init() throws ServletException {
        playlistService = Main.getPlaylistService();
        userAuthService = Main.getUserAuthService();
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        resp.setContentType("application/json;charset=UTF-8");

        logger.debug("收到获取歌单音乐列表请求");

        // 从URL路径中获取歌单ID
        String pathInfo = req.getPathInfo();
        if (pathInfo == null || pathInfo.equals("/")) {
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, "playlist.favorite.id_required");
            return;
        }

        try {
            // 提取歌单ID（路径格式：/api/user/playlist/music/{playlistId}）
            String playlistIdStr = pathInfo.substring(1); // 去掉开头的 /
            Integer playlistId = Integer.parseInt(playlistIdStr);

            // 获取歌单中的音乐列表（允许未登录访问）
            List<JsonObject> musicList = playlistService.getPlaylistMusic(playlistId);
            if (PermissionHelper.canBypassPlayability(req)) {
                for (JsonObject music : musicList) {
                    music.addProperty("playable", true);
                }
            }

            // 只有「列表为空」时才需要确认歌单是否存在：非空列表本身就证明歌单存在，
            // 常见路径因此少一次数据库往返（原实现每次请求都先查一遍歌单）
            if (musicList.isEmpty() && !playlistService.getPlaylistById(playlistId).isPresent()) {
                sendErrorResponse(resp, HttpServletResponse.SC_NOT_FOUND, "playlist.not_found");
                return;
            }

            logger.debug("获取到 {} 首音乐: playlistId={}", musicList.size(), playlistId);

            JsonObject response = new JsonObject();
            response.addProperty("success", true);
            response.addProperty("message", ApiMessages.translate("playlist.music_list_ok"));
            response.addProperty("playlistId", playlistId);

            JsonArray musicArray = new JsonArray();
            for (JsonObject music : musicList) {
                musicArray.add(music);
            }

            response.add("musicList", musicArray);
            response.addProperty("total", musicList.size());

            sendSuccessResponse(resp, response);
        } catch (NumberFormatException e) {
            logger.error("歌单ID格式错误: {}", pathInfo);
            sendErrorResponse(resp, HttpServletResponse.SC_BAD_REQUEST, "playlist.id_format_invalid");
        } catch (Exception e) {
            logger.error("处理获取歌单音乐列表请求时发生错误: {}", e.getMessage(), e);
            sendErrorResponse(resp, HttpServletResponse.SC_INTERNAL_SERVER_ERROR, "common.internal_error");
        }
    }

    /**
     * 发送成功响应
     */

    /**
     * 发送错误响应
     */
}

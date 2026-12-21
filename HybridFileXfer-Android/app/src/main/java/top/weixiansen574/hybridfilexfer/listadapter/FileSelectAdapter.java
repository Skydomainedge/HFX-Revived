package top.weixiansen574.hybridfilexfer.listadapter;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.os.RemoteException;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.l4digital.fastscroll.FastScroller;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;

import top.weixiansen574.hybridfilexfer.R;
import top.weixiansen574.hybridfilexfer.ActivityTaskOwner;
import top.weixiansen574.hybridfilexfer.EngineIpcHelper;
import top.weixiansen574.hybridfilexfer.UiTaskDiagnostics;
import top.weixiansen574.hybridfilexfer.core.ipc.IpcPayloads;
import top.weixiansen574.hybridfilexfer.aidl.IHfxEngine;
import top.weixiansen574.hybridfilexfer.core.Utils;
import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.tasks.DeleteFilesTask;
import top.weixiansen574.hybridfilexfer.tasks.ListFilesTask;

public abstract class FileSelectAdapter extends RecyclerView.Adapter<FileSelectAdapter.ViewHolder> implements FastScroller.SectionIndexer {
    Activity context;
    LayoutInflater layoutInflater;
    protected IHfxEngine engine;
    List<RemoteFile> files = new ArrayList<>();
    HashSet<RemoteFile> selectedItems = new HashSet<>();
    public View loadingView;
    public RecyclerView recyclerView;
    public LinearLayoutManager linearLayoutManager;
    public Toolbar fileSelectToolbar;
    View.OnTouchListener onTouchListener;
    private int lastSelectedCount = 0;
    private OnConfirmFileSelectionListener onConfirmFileSelectionListener;
    private LinkedList<DirPosition> positions = new LinkedList<>();
    private final int fileSystem;
    private boolean isLoading = false;
    private final android.os.Handler taskHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final ActivityTaskOwner tasks = new ActivityTaskOwner("hfx-files-ui", taskHandler::post);
    private ProgressDialog deletionProgress;
    private final List<AlertDialog> dialogs = new ArrayList<>();

    public FileSelectAdapter(Activity context, View loadingView, RecyclerView recyclerView, LinearLayoutManager
            linearLayoutManager, Toolbar fileSelectToolbar, View.OnTouchListener onTouchListener,
                             IHfxEngine engine, int fileSystem, String initialDir) {
        this.context = context;
        this.engine = engine;
        this.loadingView = loadingView;
        this.recyclerView = recyclerView;
        this.linearLayoutManager = linearLayoutManager;
        this.onTouchListener = onTouchListener;
        this.fileSelectToolbar = fileSelectToolbar;
        this.fileSystem = fileSystem;

        layoutInflater = LayoutInflater.from(context);
        String startDir = (initialDir != null && !initialDir.isEmpty()) ? initialDir : getDefaultDir();
        jump(startDir);

        fileSelectToolbar.getMenu()
                .findItem(R.id.select_all)
                .setOnMenuItemClickListener(item -> {
                    selectAll();
                    return true;
                });
        fileSelectToolbar.getMenu()
                .findItem(R.id.delete)
                .setOnMenuItemClickListener(item -> {
                    List<String> filesToDelete = new ArrayList<>(selectedItems.size());
                    for (RemoteFile file : selectedItems) {
                        filesToDelete.add(file.getPath());
                    }
                    StringBuilder sb = new StringBuilder();
                    sb.append(context.getString(R.string.que_ren_shan_chu_, selectedItems.size()));
                    if (selectedItems.size() < 4) {
                        for (String file : filesToDelete) {
                            sb.append(file).append("\n");
                        }
                    } else {
                        for (int i = 0; i < 3; i++) {
                            String file = filesToDelete.get(i);
                            sb.append(file).append("\n");
                        }
                        sb.append("……");
                    }
                    ownDialog(new AlertDialog.Builder(context)
                            .setTitle(R.string.que_ren_shan_chu)
                            .setMessage(sb.toString())
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.ok, (dialog, which) -> {
                                if (tasks.isClosed()) return;
                                cancelSelect();

                                ProgressDialog progressDialog = new ProgressDialog(context);
                                deletionProgress = progressDialog;
                                progressDialog.setCancelable(false);
                                progressDialog.setProgress(0);
                                progressDialog.setTitle(context.getString(R.string.shan_chu_zhong__));
                                progressDialog.setMessage("");
                                progressDialog.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
                                progressDialog.setMax(filesToDelete.size());
                                progressDialog.show();

                                new DeleteFilesTask(new DeleteFilesTask.EventHandler() {
                                    @Override
                                    public void onDeleting(int index, String file) {
                                        if (tasks.isClosed()) return;
                                        progressDialog.setProgress(index);
                                        progressDialog.setMessage(file);
                                    }

                                    @Override
                                    public void onFailed(int index, String file) {
                                        if (tasks.isClosed()) return;
                                        progressDialog.dismiss();
                                        ownDialog(new AlertDialog.Builder(context)
                                                .setTitle(R.string.shan_chu_wen_jian_shi_bai)
                                                .setMessage(context.getString(R.string.delete_failed_message, index, file))
                                                .setPositiveButton(R.string.ok, null)
                                                .show());
                                    }

                                    @Override
                                    public void onSuccess() {
                                        if (tasks.isClosed()) return;
                                        progressDialog.dismiss();
                                        Toast.makeText(context, R.string.file_delete_success, Toast.LENGTH_SHORT).show();
                                    }

                                    @Override
                                    public void onComplete() {
                                        if (tasks.isClosed()) return;
                                        refresh();
                                    }
                                }, this, filesToDelete).execute();
                            }).show());
                    return true;
                });
        fileSelectToolbar.setNavigationOnClickListener(v -> cancelSelect());
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        return new ViewHolder(layoutInflater.inflate(R.layout.item_file, parent, false), onTouchListener);
    }

    @SuppressLint("UseCompatLoadingForDrawables")
    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        RemoteFile item = files.get(position);
        View itemView = holder.itemView;
        holder.fileName.setText(item.getName());
        if (position == 0) { // ".." parent folder
            itemView.setBackground(null);
            holder.fileIcon.setImageDrawable(context.getDrawable(R.drawable.folder));
            itemView.setOnClickListener(v -> {
                if (!isSelectMode()) {
                    back();
                } else {
                    Toast.makeText(context, R.string.qing_xian_qu_xiao_xuan_ze, Toast.LENGTH_SHORT).show();
                }
            });
            itemView.setOnLongClickListener(null);
            holder.fileSize.setText("");
            holder.dateTime.setText("");
            return;
        }

        holder.dateTime.setText(Utils.formatDateTime(item.lastModified()));
        if (item.isDirectory()) {
            holder.fileSize.setText("");
        } else {
            holder.fileSize.setText(Utils.formatFileSize(item.getSize()));
        }
        if (selectedItems.contains(item)) {
            itemView.setBackgroundColor(context.getColor(R.color.blue_background_light));
            holder.fileIcon.setImageDrawable(context.getDrawable(R.drawable.baseline_check_circle_24));
        } else {
            itemView.setBackground(null);
            if (item.isDirectory()) {
                holder.fileIcon.setImageDrawable(context.getDrawable(R.drawable.folder));
            } else {
                holder.fileIcon.setImageDrawable(context.getDrawable(R.drawable.file));
            }
        }

        itemView.setOnLongClickListener(v -> {
            if (!isSelectMode()) {
                if (!selectedItems.contains(item)) {
                    addSelectItem(item);
                } else {
                    removeSelectItem(item);
                }
                notifyItemChanged(holder.getAdapterPosition());
            } else {
                if (selectedItems.contains(item)) {
                    onConfirmFileSelection(selectedItems);
                }
            }
            return true;
        });

        itemView.setOnClickListener(v -> {
            if (isSelectMode()) {
                if (!selectedItems.contains(item)) {
                    addSelectItem(item);
                } else {
                    removeSelectItem(item);
                }
                notifyItemChanged(holder.getAdapterPosition());
            } else if (item.isDirectory()) {
                cd(item.getPath());
            }
        });
    }

    @Override
    public int getItemCount() {
        return files.size();
    }

    public boolean isSelectMode() {
        return !selectedItems.isEmpty();
    }

    private void addSelectItem(RemoteFile item) {
        selectedItems.add(item);
        updateSelectedCount();
    }

    private void removeSelectItem(RemoteFile item) {
        selectedItems.remove(item);
        updateSelectedCount();
    }

    private void updateSelectedCount() {
        int size = selectedItems.size();
        fileSelectToolbar.setTitle(context.getString(R.string.selected_items_count, size));

        if (selectedItems.isEmpty()) {
            fileSelectToolbar.setVisibility(View.INVISIBLE);
        } else if (lastSelectedCount == 0) {
            fileSelectToolbar.setVisibility(View.VISIBLE);
        }
        lastSelectedCount = size;
    }

    protected void loading() {
        isLoading = true;
        loadingView.setAlpha(0f);
        loadingView.setVisibility(View.VISIBLE);
        loadingView.animate()
                .alpha(1f)
                .setDuration(1000);
        recyclerView.setVisibility(View.INVISIBLE);
    }

    protected void cancelLoading() {
        isLoading = false;
        loadingView.setVisibility(View.GONE);
        recyclerView.setVisibility(View.VISIBLE);
        recyclerView.scheduleLayoutAnimation();
    }

    @SuppressLint("NotifyDataSetChanged")
    protected void changeFiles(List<RemoteFile> files) {
        isLoading = false;
        loadingView.setVisibility(View.GONE);
        this.files = files;
        notifyDataSetChanged();
        recyclerView.setVisibility(View.VISIBLE);
        recyclerView.scheduleLayoutAnimation();
    }

    public void cd(String dir) {
        if (tasks.isClosed() || isLoading || positions.isEmpty()) {
            return;
        }
        loading();
        DirPosition currentPosition = positions.get(positions.size() - 1);
        currentPosition.position = linearLayoutManager.findFirstVisibleItemPosition();

        listFilesASync(dir, new ListFilesTask.CallBack() {
            @Override
            public void onResult(List<RemoteFile> files) {
                if (files != null) {
                    DirPosition dirPosition = new DirPosition(new Directory(dir, fileSystem), 0);
                    positions.add(dirPosition);
                    recyclerView.scrollToPosition(0);
                    changeFiles(files);
                } else {
                    cancelLoading();
                    Toast.makeText(context, R.string.jin_ru_mu_lu_shi_bai, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onError(Throwable th) {
                cancelLoading();
                handleListException(th);
            }
        });
    }

    public void jump(String dir) {
        if (tasks.isClosed() || isLoading) {
            return;
        }
        loading();
        listFilesASync(dir, new ListFilesTask.CallBack() {
            @Override
            public void onResult(List<RemoteFile> files) {
                if (files != null) {
                    positions = createNewDirPositions(new Directory(dir, fileSystem));
                    recyclerView.scrollToPosition(0);
                    changeFiles(files);
                } else {
                    cancelLoading();
                    Toast.makeText(context, R.string.tiao_zhuan_shi_bai, Toast.LENGTH_SHORT).show();
                    if (positions.isEmpty() && !"/".equals(dir)) {
                        jump("/");
                    }
                }
            }

            @Override
            public void onError(Throwable th) {
                cancelLoading();
                handleListException(th);
            }
        });
    }

    public void refresh() {
        if (tasks.isClosed() || isLoading) {
            return;
        }
        loading();
        listFilesASync(getCurrentDir(), new ListFilesTask.CallBack() {
            @Override
            public void onResult(List<RemoteFile> files) {
                if (files != null) {
                    if (positions.isEmpty()) {
                        positions = createNewDirPositions(new Directory(getCurrentDir(), fileSystem));
                    }
                    changeFiles(files);
                } else {
                    cancelLoading();
                    Toast.makeText(context, R.string.shua_xin_shi_bai, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onError(Throwable th) {
                cancelLoading();
                handleListException(th);
            }
        });
    }

    public void back() {
        if (tasks.isClosed() || isLoading) {
            return;
        }
        if (positions.size() < 2) {
            Toast.makeText(context, R.string.yi_jing_dao_gen_mu_lu_le, Toast.LENGTH_SHORT).show();
            return;
        }
        loading();
        DirPosition dirPosition = positions.get(positions.size() - 2);
        String dir = dirPosition.dir.path;
        listFilesASync(dir, new ListFilesTask.CallBack() {
            @Override
            public void onResult(List<RemoteFile> files) {
                if (files != null) {
                    if (files.isEmpty()) {
                        cancelLoading();
                        Toast.makeText(context, R.string.fu_mu_lu_wen_jian_shu_wei_kong, Toast.LENGTH_SHORT).show();
                    } else {
                        positions.removeLast();
                        changeFiles(files);
                        linearLayoutManager.scrollToPositionWithOffset(dirPosition.position, 0);
                    }
                } else {
                    cancelLoading();
                    Toast.makeText(context, R.string.wu_quan_fang_wen_shang_ceng_mu_lu, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onError(Throwable th) {
                cancelLoading();
                handleListException(th);
            }
        });
    }

    public abstract List<RemoteFile> listFiles(String path) throws Exception;

    protected abstract void handleListException(Throwable th);

    protected abstract String getDefaultDir();

    public abstract boolean deleteFile(String file) throws RemoteException, IOException;

    public abstract void mkdir(String parent, String child);

    private void listFilesASync(String path, ListFilesTask.CallBack callBack) {
        final IHfxEngine service = engine;
        final String side = side();
        tasks.submit(tasks.epoch(), () -> {
            List<RemoteFile> result = EngineIpcHelper.toRemoteFiles(EngineIpcHelper.unwrap(
                    service.listFilesJson(side, path), IpcPayloads.FsListResult.class));
            if (result != null) {
                Utils.sortFiles(result);
                result.add(0, new RemoteFile("..", "", 0, 0, true));
            }
            return result;
        }, callBack::onResult, failure -> {
            UiTaskDiagnostics.failure("fs-list", failure);
            callBack.onError(failure);
        });
    }

    protected abstract String side();

    protected void mkdirOwned(String parent, String child, java.util.function.Consumer<Boolean> success,
                              java.util.function.Consumer<Exception> failure) {
        final IHfxEngine service = engine;
        final String side = side();
        tasks.submit(tasks.epoch(), () -> {
            IpcPayloads.OkResult result = EngineIpcHelper.unwrap(
                    service.mkdir(side, parent, child), IpcPayloads.OkResult.class);
            return result != null && result.ok;
        }, success, error -> {
            UiTaskDiagnostics.failure("fs-mkdir", error);
            failure.accept(error);
        });
    }

    public void dispose() {
        tasks.close();
        taskHandler.removeCallbacksAndMessages(null);
        for (AlertDialog dialog : new ArrayList<>(dialogs)) dialog.dismiss();
        dialogs.clear();
        if (deletionProgress != null) {
            deletionProgress.dismiss();
            deletionProgress = null;
        }
    }

    protected boolean isDisposed() { return tasks.isClosed(); }

    protected AlertDialog ownDialog(AlertDialog dialog) {
        dialogs.add(dialog);
        dialog.setOnDismissListener(ignored -> dialogs.remove(dialog));
        return dialog;
    }

    public void setOnToTransferListener(OnConfirmFileSelectionListener onConfirmFileSelectionListener) {
        this.onConfirmFileSelectionListener = onConfirmFileSelectionListener;
    }

    @SuppressLint("NotifyDataSetChanged")
    public void cancelSelect() {
        selectedItems.clear();
        updateSelectedCount();
        notifyDataSetChanged();
    }

    @SuppressLint("NotifyDataSetChanged")
    public void selectAll() {
        if (files.isEmpty()) {
            return;
        }
        selectedItems.clear();
        selectedItems.addAll(files);
        selectedItems.remove(files.get(0));
        updateSelectedCount();
        notifyDataSetChanged();
    }

    public String getCurrentDir() {
        return getCurrentDirectory().path;
    }

    public Directory getCurrentDirectory() {
        if (positions.isEmpty()) {
            return new Directory("/", fileSystem);
        }
        return positions.get(positions.size() - 1).dir;
    }

    public interface OnConfirmFileSelectionListener {
        void onConfirmFileSelection(List<RemoteFile> selectedItems, Directory dir);
    }

    protected void onConfirmFileSelection(HashSet<RemoteFile> selectedItems) {
        List<RemoteFile> remoteFiles = new ArrayList<>(selectedItems);
        if (onConfirmFileSelectionListener != null) {
            onConfirmFileSelectionListener.onConfirmFileSelection(remoteFiles, getCurrentDirectory());
        }
    }

    private LinkedList<DirPosition> createNewDirPositions(@NotNull Directory directory) {
        LinkedList<DirPosition> dirPositions = new LinkedList<>();
        while (directory != null) {
            dirPositions.add(new DirPosition(directory, 0));
            directory = directory.parent();
        }
        Collections.reverse(dirPositions);
        return dirPositions;
    }

    private static class DirPosition {
        public Directory dir;
        public int position;

        public DirPosition(Directory dir, int position) {
            this.dir = dir;
            this.position = position;
        }
    }

    @Override
    public CharSequence getSectionText(int position) {
        if (position < 0 || position >= files.size()) {
            return "";
        }
        String name = files.get(position).getName();
        return (name == null || name.isEmpty()) ? "" : String.valueOf(name.charAt(0));
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        ImageView fileIcon;
        TextView fileName, dateTime, fileSize;

        public ViewHolder(@NonNull View itemView, View.OnTouchListener onTouchListener) {
            super(itemView);
            itemView.setOnTouchListener(onTouchListener);
            fileIcon = itemView.findViewById(R.id.file_icon);
            fileName = itemView.findViewById(R.id.file_name);
            dateTime = itemView.findViewById(R.id.date_time);
            fileSize = itemView.findViewById(R.id.file_size);
        }
    }
}

#!/usr/bin/python3 -I
"""GTK catalogue of optional packages, with APT transactions in a visible XTerm."""
import re
import subprocess
import sys
import threading
import time
from pathlib import Path


# Curated desktop programs. Other packages are installed only by exact
# name from a successfully loaded local APT index, never by a shell command.
CATALOGUE = {
    'firefox-esr': ('Firefox ESR', '浏览器', 'Fx', 'orange'),
    'geany': ('Geany', '代码编辑与构建', 'Ge', 'mint'),
    'libreoffice-writer': ('LibreOffice Writer', '文档编辑', 'W', 'blue'),
    'libreoffice-calc': ('LibreOffice Calc', '电子表格', 'C', 'mint'),
    'libreoffice-impress': ('LibreOffice Impress', '演示文稿', 'I', 'orange'),
    'atril': ('Atril', 'PDF 阅读', 'Aa', 'red'),
    'gimp': ('GIMP', '照片与图像处理', 'Gi', 'purple'),
    'inkscape': ('Inkscape', '矢量绘图', 'In', 'blue'),
    'krita': ('Krita', '数字绘画', 'Kr', 'red'),
    'meld': ('Meld', '文件和目录对比', 'Me', 'mint'),
    'gitg': ('gitg', 'Git 版本管理', 'Git', 'orange'),
    'sqlitebrowser': ('DB Browser for SQLite', '数据库管理', 'DB', 'purple'),
    'baobab': ('Baobab', '磁盘用量分析', 'Ba', 'blue'),
}

LABELS = {'install': '安装', 'remove': '移除', 'source': '安装', 'update': '更新索引'}
PROGRAM = '/usr/local/bin/cordi-software'
APT = ['/usr/bin/sudo', '-n', '/usr/bin/apt-get']
# The catalogue uses package names and Chinese labels. Limit only its own
# refreshes, leaving /etc/apt and users' terminal sessions untouched.
UPDATE = APT + ['-o', 'APT::Update::Error-Mode=any', '-o', 'Acquire::Languages=zh_CN,zh', 'update']
APT_CONFIG = Path('/etc/apt')
LISTS = Path('/var/lib/apt/lists')
STAMP = Path.home() / '.cache/cordihost/apt-update-v1'
DPKG_STATUS = Path('/var/lib/dpkg/status')
INDEX_TTL = 6 * 60 * 60
SAFE_NAME = re.compile(r'[a-z0-9][a-z0-9+.-]{0,126}[a-z0-9]')


def launch_command(package):
    """Launch only known graphical programs, never a repository search result."""
    if package not in CATALOGUE:
        raise ValueError('请通过「全部应用」打开其他程序')
    if package.startswith('libreoffice-'):
        return ['/usr/bin/libreoffice', '--' + package.split('-', 1)[1]]
    return ['/usr/bin/' + package]


def has_indexes():
    try:
        return any(path.is_file() and path.stat().st_size for path in LISTS.glob('*_binary-arm64_Packages*'))
    except OSError:
        return False


def fingerprint(paths):
    """Detect edits and atomic replacements without rereading large APT lists."""
    import hashlib
    result = hashlib.sha256()
    for path in sorted(paths):
        info = path.stat()
        result.update(repr((str(path), info.st_dev, info.st_ino, info.st_size,
                            info.st_mtime_ns, info.st_ctime_ns)).encode())
    return result.hexdigest()


def source_fingerprint():
    main = [APT_CONFIG / name for name in ('sources.list', 'apt.conf', 'trusted.gpg')]
    for name in ('sources.list.d', 'apt.conf.d', 'trusted.gpg.d', 'keyrings'):
        main.extend((APT_CONFIG / name).glob('*'))
    return fingerprint(path for path in main if path.is_file())


def index_files():
    return [path for path in LISTS.iterdir() if path.name != 'lock' and path.is_file()]


def indexes_fresh(since=0):
    # This is a cache hint only. No data from it becomes an APT argument.
    try:
        with STAMP.open(encoding='ascii') as stamp:
            saved, deadline, config, indexes = stamp.read(256).split()
        saved = float(saved)
        return (since <= saved <= time.time() < float(deadline) <= saved + INDEX_TTL
                and has_indexes() and config == source_fingerprint() and indexes == fingerprint(index_files()))
    except (OSError, ValueError):
        return False


def forget_update():
    try:
        STAMP.unlink(missing_ok=True)
    except OSError:
        pass


def update_indexes():
    """Only reuse the exact files of a successful, unexpired APT update."""
    from email.utils import parsedate_to_datetime
    from tempfile import NamedTemporaryFile
    forget_update()
    before = source_fingerprint()
    started = time.time()
    subprocess.run(UPDATE, check=True)
    if before != source_fingerprint():
        raise ValueError('更新期间软件源已更改，请重新更新索引。')
    if not has_indexes():
        raise ValueError('未找到可用的 ARM64 软件包索引。')
    try:
        files = index_files()
        published = fingerprint(files)
        releases = [path for path in files if path.name.endswith(('_InRelease', '_Release'))]
        if not releases:
            return
        # Debian stable may omit Valid-Until. Security and updates archives
        # usually have one. The earliest expiry always wins over our TTL.
        deadline = started + INDEX_TTL
        for path in releases:
            for raw in re.findall(rb'(?im)^Valid-Until:(.*)$', path.read_bytes()):
                date = parsedate_to_datetime(raw.decode('ascii').strip())
                if date.tzinfo is None:
                    return
                deadline = min(deadline, date.timestamp())
        STAMP.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        tmp = NamedTemporaryFile(mode='w', dir=STAMP.parent, delete=False)
        try:
            with tmp:
                tmp.write(f'{started} {deadline} {before} {published}\n')
            Path(tmp.name).replace(STAMP)
        finally:
            Path(tmp.name).unlink(missing_ok=True)
    except (OSError, ValueError, OverflowError):
        # An unavailable home cache or unsupported Release date should
        # cost one more refresh next time, not prevent APT from working.
        pass


def lookup(prefix):
    if not re.fullmatch(r'[a-z0-9][a-z0-9+.-]{1,63}', prefix):
        raise ValueError('请输入至少两个字符的 Debian 包名前缀')
    listing = subprocess.check_output(['/usr/bin/apt-cache', 'pkgnames', '--', prefix],
                                      text=True, timeout=75)
    package_names = sorted({p for p in listing.splitlines() if p.startswith(prefix) and SAFE_NAME.fullmatch(p)})
    return package_names[:32]


def check_candidate(package):
    if not SAFE_NAME.fullmatch(package):
        raise ValueError('无效的包名')
    info = subprocess.check_output(['/usr/bin/apt-cache', 'show', '--no-all-versions', '--', package],
                                   timeout=75, text=True)
    if 'Package: ' + package not in info.splitlines() or not any(
            line.startswith('Filename: ') for line in info.splitlines()):
        raise ValueError('未找到可安装的软件，请先更新索引')


def packages_installed():
    listing = subprocess.check_output(
        ['/usr/bin/dpkg-query', '-W', r'-f=${Package}\t${db:Status-Status}\n'],
        timeout=20, text=True,
    )
    return {line.split('\t')[0] for line in listing.splitlines() if line.endswith('\tinstalled')}


def status_version():
    status = DPKG_STATUS.stat()
    return status.st_ino, status.st_mtime_ns, status.st_size


def read_installed():
    # Another terminal can change the package database while we are reading.
    for _ in range(2):
        version = status_version()
        packages = packages_installed()
        if version == status_version():
            return version, packages
    raise OSError('软件状态正在变化，请稍后重试。')


def transaction(action, package):
    if action == 'update' and package == 'index':
        return [UPDATE]
    if action == 'source':
        check_candidate(package)
    elif package not in CATALOGUE or action not in ('install', 'remove'):
        raise ValueError('未识别的软件或操作')
    if action == 'remove':
        # dpkg refuses if another package needs this one. No autoremove.
        return [['/usr/bin/sudo', '-n', '/usr/bin/dpkg', '--remove', package]]
    install = APT + ['--no-install-recommends', '--no-remove', 'install']
    install += ['--', package] if action == 'source' else [package]
    return [install] if indexes_fresh() else [UPDATE, install]


def execute_transaction(action, package):
    commands = transaction(action, package)
    if commands[0] == UPDATE:
        update_indexes()
        if action == 'update':
            return
        if action == 'source':
            # An unlisted package must still exist in the updated archive.
            check_candidate(package)
    elif action != 'remove':
        print('复用已验证的本地索引。可在「软件源」中手动更新。', flush=True)
    try:
        subprocess.run(commands[-1], check=True)
    except (OSError, subprocess.SubprocessError):
        # A mirror may have rotated out the requested version. Don't replay
        # a failed or declined install without another user confirmation.
        if action != 'remove':
            forget_update()
            print('下次安装时将重新更新索引。', flush=True)
        raise


def run_transaction(action, package):
    if not sys.stdin.isatty() or not sys.stdout.isatty() or action not in LABELS:
        return 2
    print(f'\n  Debian   /   {LABELS[action]} {package}\n', flush=True)
    if action != 'remove':
        print('请耐心等待。若 APT 询问是否继续，请确认所需容量和依赖。', flush=True)
    success = False
    try:
        execute_transaction(action, package)
        success = action == 'update' or (package in packages_installed()) == (action != 'remove')
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f'\n操作未完成 · {error}', file=sys.stderr)
    print('\n操作完成' if success else '\n未能完成，请查看上方的详细原因。')
    input('按回车返回软件中心 ')
    return 0 if success else 1


def visible(package, search, only_installed, installed):
    if only_installed and package not in installed:
        return False
    title, description, _, _ = CATALOGUE[package]
    return search.strip().casefold() in f'{package} {title} {description}'.casefold()


STYLE = b"""
window { background: #122127; color: #e3f0ef; }
#heading { font-size: 20px; font-weight: bold; }
#count { color: #8ae4c6; font-size: 14px; }
#notice, #hint { color: #b1c6cb; font-size: 13px; }
#title { color: #e6f0f0; font-size: 16px; font-weight: bold; }
#list { background: #182c32; border-radius: 10px; }
#list > box { border-bottom: 1px solid #293e43; }
#list > box:last-child { border-bottom: none; }
entry, button { box-shadow: none; text-shadow: none; border-radius: 8px; }
entry { background: #0c191f; border: 1px solid #425c63; color: #f1f6f8; }
entry:focus { border-color: #89e5c7; }
button { background: #263c42; color: #e3f0ef; border: 1px solid #43585b; }
button:hover { background: #345158; }
button:checked { background: #315d54; color: #b7f8e5; border-color: #5cad98; }
button.install { color: #093b2f; background: #88e7c9; border-color: #88e7c9; }
button.install:hover { background: #b2f6df; }
button.remove { color: #ffbeac; }
button:disabled { opacity: .52; }
.badge { font-size: 17px; font-weight: bold; border-radius: 11px; }
.orange { color: #ffc084; background: #573929; }
.mint { color: #90e8c9; background: #1e4e47; }
.blue { color: #9ad4ff; background: #1d435d; }
.red { color: #ffb1af; background: #56353c; }
.purple { color: #d0b9ff; background: #403956; }
"""


def show():
    import gi
    gi.require_version('Gtk', '3.0')
    gi.require_version('Gdk', '3.0')
    from gi.repository import Gdk, GLib, Gtk, Pango

    GLib.set_prgname('cordi-software')
    GLib.set_application_name('软件中心')
    Gdk.set_program_class('CordiSoftware')
    css = Gtk.CssProvider()
    css.load_from_data(STYLE)
    Gtk.StyleContext.add_provider_for_screen(
        Gdk.Screen.get_default(), css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)

    window = Gtk.Window(title='软件中心', icon_name='system-software-install')
    window.set_default_size(630, 470)
    window.set_position(Gtk.WindowPosition.CENTER)
    window.connect('destroy', Gtk.main_quit)
    content = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin=16)
    window.add(content)

    def label(text, name, xalign=0):
        widget = Gtk.Label(label=text, xalign=xalign)
        widget.set_name(name)
        return widget

    header = Gtk.Box(spacing=12)
    header.pack_start(label('Debian 应用', 'heading'), True, True, 0)
    count = label('', 'count', 1)
    header.pack_end(count, False, False, 0)
    content.pack_start(header, False, False, 0)

    tools = Gtk.Box(spacing=10)
    search = Gtk.SearchEntry(placeholder_text='搜索精选软件、包名或用途')
    search.set_size_request(180, 40)
    tools.pack_start(search, True, True, 0)
    sources = Gtk.ToggleButton(label='软件源')
    tools.pack_start(sources, False, False, 0)
    selected = Gtk.ToggleButton(label='仅已安装')
    tools.pack_end(selected, False, False, 0)
    content.pack_start(tools, False, False, 0)

    source_bar = Gtk.Box(spacing=8)
    source_bar.set_no_show_all(True)
    source_bar.pack_start(label('按包名前缀，最多显示 32 项', 'hint'), True, True, 0)
    update = Gtk.Button(label='更新索引')
    find = Gtk.Button(label='查找')
    source_bar.pack_end(find, False, False, 0)
    source_bar.pack_end(update, False, False, 0)
    content.pack_start(source_bar, False, False, 0)
    for child in source_bar.get_children():
        child.show()

    scroller = Gtk.ScrolledWindow()
    scroller.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
    rows = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
    rows.set_name('list')
    scroller.add(rows)
    content.pack_start(scroller, True, True, 0)
    message = label('', 'notice')
    message.set_line_wrap(True)
    content.pack_end(message, False, False, 0)
    ready = 'Ctrl+F 搜索，回车打开唯一匹配的已装应用。点「软件源」查找更多软件。'

    installed = set()
    entries = {}
    results = {}
    busy = False
    last_status = None

    def filter_list(*_):
        total = 0
        from_apt = sources.get_active()
        term = search.get_text().strip().lower()
        for package, (row, _, _) in entries.items():
            match = not from_apt and visible(package, term, selected.get_active(), installed)
            row.set_visible(match)
            total += match
        for package, (row, _, _) in results.items():
            match = from_apt and package.startswith(term) and (not selected.get_active() or package in installed)
            row.set_visible(match)
            total += match
        count.set_text(f'{total} 款' if total else '没有匹配的软件')

    def idle(value, typing=False):
        nonlocal busy
        busy = not value
        for widget in (rows, source_bar, sources, selected):
            widget.set_sensitive(value)
        search.set_sensitive(value or typing)

    def mode_changed(*_):
        enabled = sources.get_active()
        source_bar.set_visible(enabled)
        search.set_placeholder_text('输入包名前缀，如 tree' if enabled else '搜索精选软件、包名或用途')
        message.set_text(ready if not enabled else source_hint())
        filter_list()
        search.grab_focus()

    def source_hint():
        if not has_indexes():
            return '首次使用请点「更新索引」，完成后再按包名查找。'
        return '安装时最多复用 6 小时内的索引。请核对包名与依赖，按名称卸载请使用终端。'

    def render(after):
        for listing in (entries, results):
            for package, (_, button, open_button) in listing.items():
                present = package in installed
                fixed = package in CATALOGUE
                open_button.set_visible(fixed and present)
                style = button.get_style_context()
                style.remove_class('install' if present else 'remove')
                if fixed or not present:
                    style.add_class('remove' if present else 'install')
                button.set_label(('移除' if fixed else '已安装') if present else '安装')
                button.set_sensitive(fixed or not present)
        filter_list()
        idle(True)
        message.set_text(source_hint() if sources.get_active() else ready)
        if after:
            after()

    def refresh(after=None):
        def complete(version, known, error=None):
            nonlocal last_status
            if error is not None:
                last_status = None
                installed.clear()
                idle(True)
                rows.set_sensitive(False)
                message.set_text(f'无法读取软件状态，请重新打开软件中心。{error}')
                return GLib.SOURCE_REMOVE
            last_status = version
            installed.clear()
            installed.update(known)
            render(after)
            return GLib.SOURCE_REMOVE

        def job():
            try:
                GLib.idle_add(complete, *read_installed())
            except (OSError, subprocess.SubprocessError) as error:
                GLib.idle_add(complete, None, None, str(error))

        try:
            if status_version() == last_status:
                # Searching the same local index needn't start dpkg-query.
                render(after)
                return
        except OSError as error:
            complete(None, None, str(error))
            return
        # The window and search entry remain responsive on software CPUs.
        # Keep package actions disabled until we know what is installed.
        idle(False, typing=True)
        message.set_text('正在读取已安装的软件…')
        threading.Thread(target=job, daemon=True).start()

    def refocus(*_):
        # Reflect installations made from a different desktop or PTY.
        if not busy:
            try:
                if status_version() != last_status:
                    refresh()
            except OSError:
                message.set_text('暂时无法读取 dpkg 状态。')
        return False

    def shortcut(_, event):
        if event.state & Gdk.ModifierType.CONTROL_MASK and event.keyval in (Gdk.KEY_f, Gdk.KEY_F):
            search.grab_focus()
            search.select_region(0, -1)
            return True
        return False

    def apply(_, package, index=False):
        if busy:
            return
        action = 'update' if index else ('remove' if package in installed else
                                         'install' if package in CATALOGUE else 'source')
        title = 'Debian' if index else CATALOGUE[package][0] if package in CATALOGUE else package
        if action == 'remove' and package not in CATALOGUE:
            return
        heading = '更新软件源索引？' if index else f'{LABELS[action]} {title}？'
        dialog = Gtk.MessageDialog(
            transient_for=window, modal=True, message_type=Gtk.MessageType.QUESTION,
            text=heading)
        explain = ('通过手机网络获取当前 APT 软件源的包名和版本。' if index else
                   '请先保存文件并退出应用。只请求移除这个软件包，保留依赖。' if action == 'remove' else
                   '将通过手机网络下载软件和依赖，索引过期时先更新。请为虚拟磁盘和手机保留空间。')
        details = '' if index else f'Debian 软件包  {package}\n\n'
        dialog.format_secondary_text(f'{details}{explain}\n\n进度会显示在新终端中，请勿中途关机。')
        dialog.add_button('取消', Gtk.ResponseType.CANCEL)
        dialog.add_button(LABELS[action], Gtk.ResponseType.OK)
        dialog.set_default_response(Gtk.ResponseType.CANCEL)
        accepted = dialog.run() == Gtk.ResponseType.OK
        dialog.destroy()
        if not accepted:
            return
        started = time.time()
        try:
            process = subprocess.Popen([
                '/usr/bin/xterm', '-geometry', '72x22', '-fs', '11',
                '-title', f'Debian · {package}', '-e', PROGRAM, '--transaction', action, package,
            ])
        except OSError as error:
            message.set_text(f'无法打开终端 · {error}')
            return
        idle(False)
        message.set_text(f'正在{LABELS[action]} {title}，请在新终端中查看。')

        def outcome():
            if index:
                message.set_text('索引已更新。' if process.returncode == 0 and indexes_fresh(started)
                                 else '请检查网络和软件源，未能确认更新。')
            elif (package in installed) != (action != 'remove'):
                message.set_text(f'{title} 的安装状态未更改，请检查网络、剩余空间或依赖。')

        def check():
            if process.poll() is None:
                return True
            refresh(outcome)
            return False

        GLib.timeout_add(450, check)

    def launch(_, package):
        if busy or package not in installed or package not in CATALOGUE:
            return
        try:
            GLib.spawn_async(launch_command(package))
            message.set_text(f'正在打开 {CATALOGUE[package][0]}，可在「切换窗口」中查看。')
        except GLib.Error:
            message.set_text('无法启动，请在「全部应用」中检查应用入口。')

    def add(package, title, description, short, colour):
        row = Gtk.Box(spacing=12)
        icon = label(short, 'icon', .5)
        icon.get_style_context().add_class('badge')
        icon.get_style_context().add_class(colour)
        icon.set_size_request(42, 42)
        icon.set_margin_start(12)
        icon.set_margin_top(10)
        icon.set_margin_bottom(10)
        row.pack_start(icon, False, False, 0)
        names = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=3, valign=Gtk.Align.CENTER)
        for text, field in ((title, 'title'), (f'{description}   ·   {package}', 'hint')):
            item = label(text, field)
            item.set_ellipsize(Pango.EllipsizeMode.END)
            item.set_tooltip_text(text)
            names.pack_start(item, False, False, 0)
        row.pack_start(names, True, True, 0)
        button = Gtk.Button(label='…', valign=Gtk.Align.CENTER, margin_end=12)
        button.set_size_request(82, 38)
        button.connect('clicked', apply, package)
        row.pack_end(button, False, False, 0)
        open_button = Gtk.Button(label='打开', valign=Gtk.Align.CENTER)
        open_button.set_size_request(82, 38)
        open_button.set_no_show_all(True)
        open_button.get_style_context().add_class('install')
        open_button.connect('clicked', launch, package)
        row.pack_end(open_button, False, False, 0)
        rows.pack_start(row, False, False, 0)
        row.show_all()
        return row, button, open_button

    for package, entry in CATALOGUE.items():
        entries[package] = add(package, *entry)

    def finish_lookup(packages, error):
        for row, _, _ in results.values():
            row.destroy()
        results.clear()
        for name in packages:
            results[name] = add(name, *CATALOGUE.get(name, (name, 'APT', name[:2].upper(), 'blue')))

        def outcome():
            if error:
                message.set_text(error)
            elif not packages:
                message.set_text('未找到匹配的可安装包。可更新索引或换一个包名前缀。')

        refresh(outcome)
        return GLib.SOURCE_REMOVE

    def query(*_):
        if busy:
            return
        if not sources.get_active():
            term = search.get_text().strip()
            matches = [name for name in CATALOGUE if visible(name, term, selected.get_active(), installed)]
            if term and len(matches) == 1 and matches[0] in installed:
                launch(None, matches[0])
            else:
                message.set_text('请在列表中选择应用。安装与移除需要点按钮并确认。')
            return
        if not has_indexes():
            message.set_text(source_hint())
            return
        prefix = search.get_text().strip().lower()
        idle(False)
        message.set_text('正在查询本地 APT 索引…')

        def job():
            try:
                GLib.idle_add(finish_lookup, lookup(prefix), None)
            except (OSError, ValueError, subprocess.SubprocessError) as error:
                GLib.idle_add(finish_lookup, [], str(error))
        threading.Thread(target=job, daemon=True).start()

    search.connect('search-changed', filter_list)
    search.connect('activate', query)
    sources.connect('toggled', mode_changed)
    find.connect('clicked', query)
    update.connect('clicked', apply, 'index', True)
    selected.connect('toggled', filter_list)
    window.connect('focus-in-event', refocus)
    window.connect('key-press-event', shortcut)
    window.show_all()
    search.grab_focus()
    refresh()
    Gtk.main()


if __name__ == '__main__':
    if len(sys.argv) == 1:
        show()
    elif len(sys.argv) == 4 and sys.argv[1] == '--transaction':
        sys.exit(run_transaction(sys.argv[2], sys.argv[3]))
    else:
        sys.exit(2)
